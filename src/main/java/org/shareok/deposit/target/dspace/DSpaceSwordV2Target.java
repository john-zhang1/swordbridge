package org.shareok.deposit.target.dspace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.shareok.deposit.credentials.CredentialProvider;
import org.shareok.deposit.domain.Doi;
import org.shareok.deposit.target.DepositHandle;
import org.shareok.deposit.target.DepositTargetException;
import org.shareok.deposit.target.DoiLookup;
import org.shareok.deposit.target.ErrorClass;
import org.shareok.deposit.target.DepositStatus;
import org.shareok.deposit.target.DepositStatus.RemoteState;
import org.shareok.deposit.target.TargetProfile;
import org.shareok.deposit.target.swordv2.SwordV2Target;
import org.shareok.deposit.xml.SafeXml;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;

/**
 * DSpace quirks only: DSpace's state URIs; the handle, which DSpace puts in the
 * receipt's {@code rel="alternate"} link (its canonical handle URL) once the item is archived; and
 * file names, which DSpace's SWORD server percent-decodes (see {@link #contentDisposition}); and the DOI
 * duplicate check, which SWORD cannot do and the DSpace REST API can (see {@link #findByDoi}).
 *
 * <p>A reviewer rejection in DSpace's XML workflow sends the item back to the submitter's
 * workspace, so a completed deposit reporting {@code inprogress} again means it was rejected; the
 * orchestrator, not this adapter, draws that conclusion.
 */
public class DSpaceSwordV2Target extends SwordV2Target implements DoiLookup {

    private static final Logger log = LoggerFactory.getLogger(DSpaceSwordV2Target.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int PAGE = 100;
    private static final String[] DOI_FIELDS = {"dc.identifier.doi", "dc.identifier"};

    private final HttpClient http;

    static final String STATE_PREFIX = "http://dspace.org/state/";
    /** Handle at the end of the canonical URL: prefix (dotted digits) / suffix. */
    private static final Pattern HANDLE = Pattern.compile("(\\d+(?:\\.\\d+)*/[^/?#\\s]+)$");

    public DSpaceSwordV2Target(TargetProfile profile, CredentialProvider credentials, HttpClient http, Clock clock) {
        super(profile, credentials, http, clock);
        this.http = http;
    }

    @Override
    protected RemoteState mapState(String stateUri) {
        if (stateUri == null || !stateUri.startsWith(STATE_PREFIX)) {
            return RemoteState.UNKNOWN;
        }
        return switch (stateUri.substring(STATE_PREFIX.length())) {
            case "inprogress" -> RemoteState.IN_PROGRESS;
            case "inreview" -> RemoteState.IN_REVIEW;
            case "archived" -> RemoteState.ARCHIVED;
            case "withdrawn" -> RemoteState.WITHDRAWN;
            default -> RemoteState.UNKNOWN;
        };
    }

    @Override
    protected String identifierFor(DepositHandle handle, String onBehalfOf) {
        Element root = fetchReceipt(handle, onBehalfOf).getDocumentElement();
        for (Element l : SafeXml.children(root, ATOM, "link")) {
            if ("alternate".equals(l.getAttribute("rel"))) {
                String handleId = handleFromUrl(l.getAttribute("href"));
                if (handleId != null) {
                    return handleId;
                }
            }
        }
        return null;
    }

    /**
     * DSpace 9.2's SWORD server (io.gdcc sword2-server 2.0.0) percent-decodes the plain {@code filename}
     * parameter and does not understand RFC 5987 {@code filename*}: it stores the value with the
     * {@code UTF-8''} prefix still attached, and raw UTF-8 in the header gets a 400. Measured
     * 2026-11-11 against the local instance. So the whole name is percent-encoded, including
     * {@code %}, {@code +} and spaces, which keeps ASCII names intact through the server's decoding.
     */
    @Override
    protected String contentDisposition(String filename) {
        return "attachment; filename=\"" + URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20")
                + "\"";
    }

    /**
     * Archived items with this DOI, via DSpace discovery ({@code GET <restApi>/discover/search/objects}).
     *
     * <p>Measured on SHAREOK data 2026-11-11: DOIs live in dc.identifier.doi (a few in dc.identifier),
     * in several forms, and the discovery field is tokenised. A phrase query therefore finds every
     * form ({@code 10.x/y} matches a stored {@code https://doi.org/10.x/y}) but also longer DOIs
     * ({@code 10.15763/11244} matched 45 items). So search only collects candidates and the DOIs are
     * then compared exactly, after normalising, in Java.
     *
     * <p>The search is anonymous: it needs only public data, so the service account's password is
     * not sent there. It therefore sees discoverable, publicly readable archived items. Items in
     * review or restricted are not visible; the service's own records and entry reconciliation
     * cover deposits made through this service.
     */
    @Override
    public List<ExistingItem> findByDoi(String doi) {
        String key = Doi.key(doi);
        if (key == null) {
            return List.of();
        }
        if (profile.restApi() == null) {
            throw new DepositTargetException(ErrorClass.CONFIGURATION, 0,
                    "target " + id() + " has no restApi; the DOI duplicate check cannot run");
        }
        String phrase = "\"" + Doi.bare(doi).replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        String query = DOI_FIELDS[0] + ":" + phrase + " OR " + DOI_FIELDS[1] + ":" + phrase;
        String base = profile.restApi().toString().replaceAll("/+$", "");
        // Every candidate is compared, page by page: stopping after the first page would answer
        // "not there" for an item that is merely further down the list.
        List<ExistingItem> out = new ArrayList<>();
        for (int page = 0; ; page++) {
            JsonNode result = search(base, query, page);
            long total = result.path("page").path("totalElements").asLong();
            if (total > (long) PAGE * MAX_PAGES) {
                throw new DepositTargetException(ErrorClass.PERMANENT, 200, "DOI check: " + total
                        + " candidates, more than the " + PAGE * MAX_PAGES + " that can be compared");
            }
            out.addAll(matches(result, key));
            if ((long) (page + 1) * PAGE >= total) {
                return out;
            }
        }
    }

    /** At most this many pages of {@link #PAGE} search candidates are compared; more is refused, not ignored. */
    static final int MAX_PAGES = 20;

    private JsonNode search(String base, String query, int page) {
        URI uri = URI.create(base + "/discover/search/objects?dsoType=ITEM&size=" + PAGE + "&page=" + page + "&query="
                + URLEncoder.encode(query, StandardCharsets.UTF_8));
        HttpRequest req = HttpRequest.newBuilder(uri).timeout(profile.requestTimeout())
                .header("Accept", "application/json").header("User-Agent", "swordbridge/0.1").GET().build();
        HttpResponse<byte[]> r;
        try {
            r = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        } catch (HttpTimeoutException e) {
            throw new DepositTargetException(ErrorClass.RETRYABLE, 0, "DOI check: timed out", e);
        } catch (IOException e) {
            throw new DepositTargetException(ErrorClass.RETRYABLE, 0, "DOI check: " + e.getClass().getSimpleName(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DepositTargetException(ErrorClass.RETRYABLE, 0, "DOI check: interrupted", e);
        }
        log.info("target={} op=\"doi check\" GET {} page {} -> {}", id(), base + "/discover/search/objects", page,
                r.statusCode());
        if (r.statusCode() != 200) {
            ErrorClass ec = r.statusCode() >= 500 || r.statusCode() == 429 ? ErrorClass.RETRYABLE : ErrorClass.CONFIGURATION;
            throw new DepositTargetException(ec, r.statusCode(), "DOI check: HTTP " + r.statusCode());
        }
        try {
            return JSON.readTree(r.body()).path("_embedded").path("searchResult");
        } catch (IOException e) {
            throw new DepositTargetException(ErrorClass.RETRYABLE, 200, "DOI check: unparseable response", e);
        }
    }

    List<ExistingItem> matches(JsonNode result, String key) {
        List<ExistingItem> out = new ArrayList<>();
        for (JsonNode o : result.path("_embedded").path("objects")) {
            JsonNode item = o.path("_embedded").path("indexableObject");
            boolean same = false;
            for (String field : DOI_FIELDS) {
                for (JsonNode v : item.path("metadata").path(field)) {
                    same |= key.equals(Doi.key(v.path("value").asText()));
                }
            }
            if (same) {
                String handle = item.path("handle").asText(null);
                String ident = handle != null ? handle : item.path("uuid").asText();
                out.add(new ExistingItem(ident, item.path("name").asText(null),
                        handle != null ? profile.itemUrlBase() + handle : null, RemoteState.ARCHIVED));
            }
        }
        return out;
    }

    /**
     * Limits of the depositor-items check for drafts, where it runs on every DOI edit and must stay
     * quick: past them it answers with what it found so far (logged as partial). The check before a
     * deposit is sent has no such shortcut.
     */
    public static final int MAX_COLLECTIONS = 20;
    public static final int MAX_RECEIPTS = 300;
    /**
     * The most receipts the check before sending will read: about 0.3 s each on DSpace 9.2, six at
     * a time, so up to a couple of minutes. A depositor with more items than this is refused with
     * an error (and an ALERT) rather than passed unchecked.
     */
    public static final int MAX_RECEIPTS_EXHAUSTIVE = 2000;

    /**
     * The depositor's items with this DOI, from the SWORD collection listings On-Behalf-Of them (their
     * archived, workspace and workflow items) and each receipt's {@code dcterms:identifier}, which
     * {@code swordv2-server.simpledc.identifier} maps back from the DOI field. A match's state comes
     * from its statement; withdrawn and deleted items don't count.
     *
     * <p>{@code exhaustive}: all their items in all the collections are read, or the call fails.
     * Otherwise it stops at {@link #MAX_COLLECTIONS} / {@link #MAX_RECEIPTS}.
     */
    @Override
    public List<ExistingItem> findDepositorItemsByDoi(String doi, String onBehalfOf,
                                                      java.util.Collection<URI> collections,
                                                      java.util.Set<URI> ignore, boolean exhaustive) {
        String key = Doi.key(doi);
        if (key == null || onBehalfOf == null || onBehalfOf.isBlank()) {
            return List.of();
        }
        int maxCollections = exhaustive ? Integer.MAX_VALUE : MAX_COLLECTIONS;
        int maxReceipts = exhaustive ? MAX_RECEIPTS_EXHAUSTIVE : MAX_RECEIPTS;
        // The listings first (one request per collection), so the size of the job is known before
        // any receipt is read.
        List<URI> entries = new ArrayList<>();
        int listed = 0;
        boolean partial = false;
        for (URI collection : collections) {
            if (listed >= maxCollections || entries.size() > maxReceipts) {
                partial = true;
                break;
            }
            listed++;
            entries.addAll(depositorEntries(collection, onBehalfOf));
        }
        partial |= entries.size() > maxReceipts;
        if (partial && exhaustive) {
            throw new DepositTargetException(ErrorClass.PERMANENT, 0, "DOI check: the depositor has more than "
                    + maxReceipts + " items in the repository, too many to check each for this DOI");
        }
        if (partial) {
            log.warn("target={} depositor DOI check is partial: {} of {} collection(s) listed, {} item(s), the first "
                    + "{} read (draft check; the check before sending reads all)", id(), listed, collections.size(),
                    entries.size(), Math.min(entries.size(), maxReceipts));
            entries = entries.subList(0, Math.min(entries.size(), maxReceipts));
        }
        List<ExistingItem> out = new ArrayList<>();
        List<Receipt> receipts = receipts(entries, onBehalfOf);
        for (Receipt r : receipts) {
            if (ignore.contains(r.handle().editIri())
                    || r.terms("identifier").stream().noneMatch(v -> key.equals(Doi.key(v)))) {
                continue;
            }
            DepositStatus st = status(r.handle(), onBehalfOf);
            if (st.state() == RemoteState.WITHDRAWN || st.state() == RemoteState.GONE) {
                continue;
            }
            String handle = st.identifier();
            out.add(new ExistingItem(handle != null ? handle : r.handle().editIri().toString(),
                    r.title().isEmpty() ? null : r.title(),
                    handle != null ? profile.itemUrlBase() + handle : null, st.state()));
        }
        log.info("target={} depositor DOI check{}: {} receipt(s) in {} collection(s), {} match", id(),
                exhaustive ? " (before sending)" : "", receipts.size(), listed, out.size());
        return out;
    }

    static String handleFromUrl(String url) {
        if (url == null) {
            return null;
        }
        Matcher m = HANDLE.matcher(url.trim());
        return m.find() ? m.group(1) : null;
    }
}
