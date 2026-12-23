package org.shareok.deposit.target.swordv2;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.shareok.deposit.credentials.CredentialException;
import org.shareok.deposit.credentials.CredentialProvider;
import org.shareok.deposit.target.DepositHandle;
import org.shareok.deposit.target.DepositRecovery;
import org.shareok.deposit.target.DepositRequest;
import org.shareok.deposit.target.DepositStatus;
import org.shareok.deposit.target.DepositStatus.RemoteState;
import org.shareok.deposit.target.DepositTarget;
import org.shareok.deposit.target.DepositTargetException;
import org.shareok.deposit.target.ErrorClass;
import org.shareok.deposit.target.ServiceDescription;
import org.shareok.deposit.target.ServiceDescription.CollectionInfo;
import org.shareok.deposit.target.StagedFile;
import org.shareok.deposit.target.TargetId;
import org.shareok.deposit.target.TargetProfile;
import org.shareok.deposit.xml.AtomEntryWriter;
import org.shareok.deposit.xml.SafeXml;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

/**
 * SWORD v2 client implementing the multi-step deposit: Atom entry, then binary media to the EM-IRI,
 * then completion on the Edit-IRI; status from the OAI-ORE Statement.
 *
 * <p>Behaviour that differs from the SWORD v2 spec was measured against DSpace 9.2 and is handled
 * here, not left to callers:
 * <ul>
 *   <li>A rejected password is a <b>403</b>, not a 401. A 403 is therefore re-probed against the
 *       service document without On-Behalf-Of: if that is also refused, the service account's
 *       credential is bad ({@link ErrorClass#CONFIGURATION}); otherwise the depositor lacks rights
 *       ({@link ErrorClass#AUTHORIZATION}).</li>
 *   <li>Every SWORD error document is replaced by a bare <b>500</b>, so a 500 is
 *       {@link ErrorClass#AMBIGUOUS}: the caller reconciles against the Statement.</li>
 *   <li>The Atom Statement can be malformed XML, so status always reads the RDF/ORE Statement.</li>
 * </ul>
 * Credentials are resolved for every call and are never logged; log lines carry method, URL,
 * status and duration only.
 *
 * <p>{@link DepositRecovery}: the SWORD collection listing ({@code GET} on the Col-IRI with
 * On-Behalf-Of; DSpace lists the depositor's archived, workspace and workflow items in that
 * collection) plus each receipt's {@code dcterms:source}, which holds the source publication URI.
 * Titles are deliberately not used to pre-filter: a title that came back slightly different would
 * hide the item and lead to a duplicate.
 */
public class SwordV2Target implements DepositTarget, DepositRecovery {

    public static final String SWORD = "http://purl.org/net/sword/terms/";
    public static final String APP = "http://www.w3.org/2007/app";
    public static final String ATOM = "http://www.w3.org/2005/Atom";
    public static final String RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
    public static final String ORE = "http://www.openarchives.org/ore/terms/";
    public static final String DC_ELEMENTS = "http://purl.org/dc/elements/1.1/";
    public static final String DCTERMS = "http://purl.org/dc/terms/";
    static final String STATEMENT_REL = SWORD + "statement";
    static final Duration SERVICE_DOCUMENT_TTL = Duration.ofHours(1);
    private static final int MAX_ERROR_TEXT = 300;

    private static final Logger log = LoggerFactory.getLogger(SwordV2Target.class);

    protected final TargetProfile profile;
    private final CredentialProvider credentials;
    private final HttpClient http;
    private final Clock clock;
    private volatile ServiceDescription cachedDescription;
    private volatile Instant cachedAt = Instant.EPOCH;
    /** Records each HTTP call (target, operation, status, nanos); set by the registry, no-op otherwise. */
    private volatile RequestObserver observer = (op, status, nanos) -> { };

    /** Receives one record per HTTP call to the repository, for the request metrics. */
    @FunctionalInterface
    public interface RequestObserver {
        void observe(String operation, String status, long nanos);
    }

    public void observeRequests(RequestObserver observer) {
        this.observer = observer;
    }

    public SwordV2Target(TargetProfile profile, CredentialProvider credentials, HttpClient http, Clock clock) {
        this.profile = profile;
        this.credentials = credentials;
        this.http = http;
        this.clock = clock;
    }

    @Override
    public TargetId id() {
        return profile.targetId();
    }

    public TargetProfile profile() {
        return profile;
    }

    // ---------------------------------------------------------------- protocol steps

    @Override
    public ServiceDescription describe() {
        ServiceDescription cached = cachedDescription;
        if (cached != null && clock.instant().isBefore(cachedAt.plus(SERVICE_DOCUMENT_TTL))) {
            return cached;
        }
        HttpResponse<byte[]> r = send("service document", get(profile.serviceDocument(), null), null);
        expect(r, "service document", null, 200);
        ServiceDescription fresh = parseServiceDocument(r.body());
        cachedDescription = fresh;
        cachedAt = clock.instant();
        return fresh;
    }

    /**
     * The service document On-Behalf-Of a user. Measured on DSpace 9.2 (2026-11-12): a user with
     * submit rights gets 200 listing their collections; a user without gets 200 with none; an
     * unknown user gets 403, while the same request without On-Behalf-Of is 200. So a 403 here is
     * re-probed without On-Behalf-Of: 200 means "no such user" (empty), otherwise the service
     * account's own credential is the problem.
     */
    @Override
    public java.util.Optional<ServiceDescription> describeFor(String onBehalfOf) {
        if (onBehalfOf == null || onBehalfOf.isBlank()) {
            return java.util.Optional.of(describe());
        }
        HttpResponse<byte[]> r = send("service document for depositor", get(profile.serviceDocument(), onBehalfOf),
                onBehalfOf);
        if (r.statusCode() == 200) {
            return java.util.Optional.of(parseServiceDocument(r.body()));
        }
        if (r.statusCode() == 403) {
            HttpResponse<byte[]> probe = send("credential probe", get(profile.serviceDocument(), null), null);
            if (probe.statusCode() == 200) {
                return java.util.Optional.empty();
            }
            throw new DepositTargetException(ErrorClass.CONFIGURATION, probe.statusCode(),
                    "service account credential rejected: service document returned " + probe.statusCode());
        }
        throw classify(r, "service document for depositor", onBehalfOf);
    }

    @Override
    public DepositHandle createDeposit(DepositRequest req) {
        String obo = onBehalfOf(req.onBehalfOf());
        CollectionInfo col = describe().collection(req.collection()).orElseThrow(() -> new DepositTargetException(
                ErrorClass.CONFIGURATION, 0,
                "collection " + req.collection() + " is not offered to the service account in the service document"));
        String media = profile.packaging().media();
        if (!col.acceptPackaging().contains(media)) {
            throw new DepositTargetException(ErrorClass.CONFIGURATION, 0,
                    "collection does not advertise packaging " + media + " (advertises " + col.acceptPackaging() + ")");
        }
        if (obo != null && !col.mediation()) {
            throw new DepositTargetException(ErrorClass.CONFIGURATION, 0,
                    "profile sends On-Behalf-Of but the collection does not advertise mediation");
        }
        String entry = AtomEntryWriter.write(req.metadata(), req.slug(), clock.instant());
        HttpRequest.Builder b = request(req.collection(), obo)
                .header("Content-Type", "application/atom+xml;type=entry")
                .header("In-Progress", "true")
                .header("Slug", req.slug())
                .POST(HttpRequest.BodyPublishers.ofString(entry, StandardCharsets.UTF_8));
        HttpResponse<byte[]> r = send("create entry", b, obo);
        expect(r, "create entry", obo, 201);
        return parseReceipt(r.body());
    }

    @Override
    public void addFile(DepositHandle handle, StagedFile file, String onBehalfOf) {
        String obo = onBehalfOf(onBehalfOf);
        HttpRequest.Builder b;
        try {
            b = request(handle.editMediaIri(), obo)
                    .header("Content-Type", file.contentType())
                    .header("Content-Disposition", contentDisposition(file.filename()))
                    .header("Content-MD5", file.md5Hex())
                    .header("Packaging", profile.packaging().media())
                    .header("In-Progress", "true")
                    .POST(HttpRequest.BodyPublishers.ofFile(file.path()));
        } catch (FileNotFoundException e) {
            throw new DepositTargetException(ErrorClass.PERMANENT, 0, "staged file is missing: " + file.filename());
        }
        HttpResponse<byte[]> r = send("add file", b, obo);
        expect(r, "add file", obo, 201, 200, 204);
    }

    @Override
    public void complete(DepositHandle handle, String onBehalfOf) {
        String obo = onBehalfOf(onBehalfOf);
        HttpRequest.Builder b = request(handle.editIri(), obo)
                .header("In-Progress", "false")
                .POST(HttpRequest.BodyPublishers.noBody());
        HttpResponse<byte[]> r = send("complete", b, obo);
        expect(r, "complete", obo, 200, 204);
    }

    @Override
    public DepositStatus status(DepositHandle handle, String onBehalfOf) {
        String obo = onBehalfOf(onBehalfOf);
        HttpRequest.Builder b = get(handle.statementIri(), obo).header("Accept", "application/rdf+xml");
        HttpResponse<byte[]> r = send("statement", b, obo);
        if (r.statusCode() == 404) {
            requireAnswering("statement");
            return new DepositStatus(RemoteState.GONE, null, List.of(), null);
        }
        expect(r, "statement", obo, 200);
        OreStatement s = parseOreStatement(r.body());
        RemoteState state = mapState(s.stateUri());
        String identifier = state == RemoteState.ARCHIVED ? identifierFor(handle, obo) : null;
        return new DepositStatus(state, s.stateUri(), s.fileNames(), identifier);
    }

    @Override
    public void withdraw(DepositHandle handle, String onBehalfOf) {
        String obo = onBehalfOf(onBehalfOf);
        HttpResponse<byte[]> r = send("withdraw", request(handle.editIri(), obo).DELETE(), obo);
        if (r.statusCode() == 404) {
            requireAnswering("withdraw");
            return; // already gone: withdrawing is idempotent
        }
        expect(r, "withdraw", obo, 204, 200);
    }

    @Override
    public List<DepositHandle> findDeposits(URI collection, String sourceUri, String onBehalfOf) {
        List<Receipt> listed = depositorReceipts(collection, onBehalfOf, Integer.MAX_VALUE);
        List<DepositHandle> found = listed.stream().filter(r -> sourceUri.equals(r.term("source")))
                .map(Receipt::handle).toList();
        log.info("target={} recovery: {} deposit(s) listed, {} match the source", id(), listed.size(), found.size());
        return found;
    }

    /** A deposit's receipt, as read from its Edit-IRI. */
    public record Receipt(DepositHandle handle, String title, Element entry) {
        /** All values of a dcterms term in the receipt. */
        public List<String> terms(String name) {
            List<String> out = new ArrayList<>();
            for (Element e : SafeXml.children(entry, DCTERMS, name)) {
                out.add(e.getTextContent().strip());
            }
            return out;
        }

        public String term(String name) {
            List<String> all = terms(name);
            return all.isEmpty() ? "" : all.get(0);
        }
    }

    /**
     * The depositor's deposits in a collection, each with its receipt: a GET on the Col-IRI
     * On-Behalf-Of the depositor (DSpace lists their archived, workspace and workflow items there,
     * whatever channel created them), then each entry's Edit-IRI. At most {@code max} receipts are read.
     */
    public List<Receipt> depositorReceipts(URI collection, String onBehalfOf, int max) {
        List<URI> ids = depositorEntries(collection, onBehalfOf);
        return receipts(ids.size() > max ? ids.subList(0, max) : ids, onBehalfOf);
    }

    /** The Edit-IRIs of the depositor's deposits in a collection: the listing only, one request. */
    public List<URI> depositorEntries(URI collection, String onBehalfOf) {
        String obo = onBehalfOf(onBehalfOf);
        HttpResponse<byte[]> r = send("list collection", get(collection, obo).header("Accept", "application/atom+xml"),
                obo);
        expect(r, "list collection", obo, 200);
        Element feed = xml(r.body()).getDocumentElement();
        List<URI> ids = new ArrayList<>();
        for (Element e : SafeXml.children(feed, ATOM, "entry")) {
            String id = text(e, ATOM, "id");
            if (!id.isEmpty()) {
                ids.add(URI.create(id));
            }
        }
        return ids;
    }

    /** The receipts of these deposits (those deleted meanwhile are left out). */
    public List<Receipt> receipts(List<URI> ids, String onBehalfOf) {
        String obo = onBehalfOf(onBehalfOf);
        // One receipt per request, ~0.3 s each on DSpace 9.2: fetched RECEIPT_CONCURRENCY at a time.
        java.util.Map<String, String> mdc = org.slf4j.MDC.getCopyOfContextMap();
        java.util.concurrent.Semaphore slots = new java.util.concurrent.Semaphore(RECEIPT_CONCURRENCY);
        List<java.util.concurrent.Future<Receipt>> pending = new ArrayList<>();
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (URI id : ids) {
                pending.add(pool.submit(() -> {
                    if (mdc != null) {
                        org.slf4j.MDC.setContextMap(mdc);
                    }
                    slots.acquire();
                    try {
                        return receipt(id, obo);
                    } finally {
                        slots.release();
                    }
                }));
            }
            List<Receipt> out = new ArrayList<>();
            for (java.util.concurrent.Future<Receipt> f : pending) {
                Receipt rc = f.get();
                if (rc != null) {
                    out.add(rc);
                }
            }
            return out;
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof DepositTargetException dte) {
                throw dte;
            }
            throw new DepositTargetException(ErrorClass.RETRYABLE, 0, "receipts: " + e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DepositTargetException(ErrorClass.RETRYABLE, 0, "receipts: interrupted");
        }
    }

    /** At most this many receipt requests at once, so a listing doesn't flood the repository. */
    static final int RECEIPT_CONCURRENCY = 6;

    /** One receipt, or null if the deposit was deleted since the listing. */
    private Receipt receipt(URI id, String obo) {
        // no Accept header: with application/atom+xml DSpace answers with the Atom statement instead
        HttpResponse<byte[]> rr = send("receipt", get(id, obo), obo);
        if (rr.statusCode() == 404) {
            return null;
        }
        expect(rr, "receipt", obo, 200);
        Element receipt = xml(rr.body()).getDocumentElement();
        return new Receipt(parseReceipt(rr.body()), text(receipt, ATOM, "title"), receipt);
    }

    // ---------------------------------------------------------------- repository-specific hooks

    /** Maps a Statement state URI to a {@link RemoteState}. SWORD leaves state URIs to the server. */
    protected RemoteState mapState(String stateUri) {
        return RemoteState.UNKNOWN;
    }

    /** The persistent identifier of an archived deposit, or null if the target cannot say. */
    protected String identifierFor(DepositHandle handle, String onBehalfOf) {
        return null;
    }

    /** GET the deposit receipt (Edit-IRI) as a DOM, for subclasses that read more from it. */
    protected Document fetchReceipt(DepositHandle handle, String onBehalfOf) {
        HttpResponse<byte[]> r = send("receipt", get(handle.editIri(), onBehalfOf), onBehalfOf);
        expect(r, "receipt", onBehalfOf, 200);
        return xml(r.body());
    }

    // ---------------------------------------------------------------- HTTP

    private String onBehalfOf(String depositor) {
        return profile.onBehalfOf() && depositor != null && !depositor.isBlank() ? depositor : null;
    }

    private HttpRequest.Builder request(URI uri, String obo) {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                .timeout(profile.requestTimeout())
                .header("User-Agent", "swordbridge/0.1");
        if (obo != null) {
            b.header("On-Behalf-Of", obo);
        }
        return b;
    }

    private HttpRequest.Builder get(URI uri, String obo) {
        return request(uri, obo).GET();
    }

    private HttpResponse<byte[]> send(String op, HttpRequest.Builder builder, String obo) {
        String authorization;
        try {
            authorization = credentials.resolve(profile.credentialRef()).basicAuthorization();
        } catch (CredentialException e) {
            observer.observe(op, "credential_error", 0);
            throw new DepositTargetException(ErrorClass.CONFIGURATION, 0, op + ": " + e.getMessage());
        }
        HttpRequest req = builder.header("Authorization", authorization).build();
        long t0 = System.nanoTime();
        try {
            HttpResponse<byte[]> r = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            observer.observe(op, Integer.toString(r.statusCode()), System.nanoTime() - t0);
            log.info("target={} op=\"{}\" {} {} -> {} ({} ms)", id(), op, req.method(), req.uri(), r.statusCode(),
                    (System.nanoTime() - t0) / 1_000_000);
            return r;
        } catch (HttpTimeoutException e) {
            observer.observe(op, "timeout", System.nanoTime() - t0);
            log.warn("target={} op=\"{}\" {} {} timed out", id(), op, req.method(), req.uri());
            throw new DepositTargetException(ErrorClass.RETRYABLE, 0, op + ": timed out", e);
        } catch (IOException e) {
            observer.observe(op, "io_error", System.nanoTime() - t0);
            log.warn("target={} op=\"{}\" {} {} failed: {}", id(), op, req.method(), req.uri(), e.getClass().getSimpleName());
            throw new DepositTargetException(ErrorClass.RETRYABLE, 0, op + ": " + e.getClass().getSimpleName(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DepositTargetException(ErrorClass.RETRYABLE, 0, op + ": interrupted", e);
        }
    }

    /**
     * A 404 for one deposit means "deleted" only while the SWORD interface itself is answering. If
     * SWORD is switched off, moved or still starting, every IRI is a 404, and reading that as
     * "gone" would mark every deposit in review as rejected. So the service document is asked
     * first: anything but a 200 there makes the 404 a retryable failure, not an answer.
     */
    private void requireAnswering(String op) {
        HttpResponse<byte[]> probe = send("availability probe", get(profile.serviceDocument(), null), null);
        if (probe.statusCode() == 200) {
            return;
        }
        if (probe.statusCode() == 401 || probe.statusCode() == 403) {
            throw classify(probe, "service document", null);
        }
        throw new DepositTargetException(ErrorClass.RETRYABLE, 404, op + ": HTTP 404, but the service document "
                + "answers HTTP " + probe.statusCode() + " too: the repository's SWORD interface is not answering, "
                + "so the deposit is not taken to be deleted");
    }

    private void expect(HttpResponse<byte[]> r, String op, String obo, int... ok) {
        for (int s : ok) {
            if (r.statusCode() == s) {
                return;
            }
        }
        throw classify(r, op, obo);
    }

    /** Turns an unexpected response into a classified exception (see class javadoc). */
    DepositTargetException classify(HttpResponse<byte[]> r, String op, String obo) {
        int s = r.statusCode();
        String detail = swordErrorSummary(r.body());
        String msg = op + ": HTTP " + s + (detail.isEmpty() ? "" : " — " + detail);
        return switch (s) {
            case 401 -> new DepositTargetException(ErrorClass.CONFIGURATION, s, msg + " (no usable credentials sent)");
            case 403 -> classifyForbidden(op, obo, msg);
            case 413 -> new DepositTargetException(ErrorClass.PERMANENT, s, msg + " (file too large for the repository)");
            case 408, 429, 502, 503, 504 -> new DepositTargetException(ErrorClass.RETRYABLE, s, msg);
            case 500 -> new DepositTargetException(ErrorClass.AMBIGUOUS, s, msg
                    + " (DSpace 9.2 also reports rejected requests this way; reconcile before retrying)");
            default -> new DepositTargetException(ErrorClass.PERMANENT, s, msg);
        };
    }

    private DepositTargetException classifyForbidden(String op, String obo, String msg) {
        if ("service document".equals(op)) {
            // The service document needs nothing but a valid login: the credential itself was refused.
            return new DepositTargetException(ErrorClass.CONFIGURATION, 403,
                    msg + " (service account credential rejected)");
        }
        HttpResponse<byte[]> probe;
        try {
            probe = send("credential probe", get(profile.serviceDocument(), null), null);
        } catch (DepositTargetException e) {
            return new DepositTargetException(ErrorClass.RETRYABLE, 403, msg + " (credential probe failed: "
                    + e.getMessage() + ")");
        }
        if (probe.statusCode() == 200) {
            return new DepositTargetException(ErrorClass.AUTHORIZATION, 403,
                    msg + (obo == null ? " (the service account may not deposit to this collection)"
                            : " (the depositor may not deposit to this collection)"));
        }
        cachedDescription = null;
        return new DepositTargetException(ErrorClass.CONFIGURATION, 403,
                msg + " (service account credential rejected: service document returned " + probe.statusCode() + ")");
    }

    /** Short, single-line summary of a sword:error document, or "" if the body is not one. */
    static String swordErrorSummary(byte[] body) {
        if (body == null || body.length == 0) {
            return "";
        }
        try {
            Element root = SafeXml.parse(body).getDocumentElement();
            if (!"error".equals(root.getLocalName()) || !SWORD.equals(root.getNamespaceURI())) {
                return "";
            }
            String href = root.getAttribute("href");
            String summary = text(root, ATOM, "summary");
            String verbose = text(root, SWORD, "verboseDescription");
            String out = href + (summary.isEmpty() ? "" : ": " + summary)
                    + (verbose.isEmpty() ? "" : " (" + verbose + ")");
            out = out.replaceAll("\\s+", " ").trim();
            return out.length() > MAX_ERROR_TEXT ? out.substring(0, MAX_ERROR_TEXT) + "…" : out;
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** The Content-Disposition header for a file upload; repositories that parse it oddly override this. */
    protected String contentDisposition(String filename) {
        return rfc6266ContentDisposition(filename);
    }

    /**
     * RFC 6266 Content-Disposition. The plain {@code filename} is an ASCII fallback with quotes and
     * control characters removed; {@code filename*} carries the real UTF-8 name when it differs.
     */
    public static String rfc6266ContentDisposition(String filename) {
        StringBuilder ascii = new StringBuilder();
        filename.codePoints().forEach(cp -> {
            if (cp >= 0x20 && cp < 0x7F && cp != '"' && cp != '\\') {
                ascii.appendCodePoint(cp);
            } else if (cp >= 0x7F || cp == '"' || cp == '\\') {
                ascii.append('_');
            }
        });
        String header = "attachment; filename=\"" + ascii + "\"";
        if (!ascii.toString().equals(filename)) {
            header += "; filename*=UTF-8''" + URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        }
        return header;
    }

    // ---------------------------------------------------------------- parsing

    /**
     * A response body as XML. A body that cannot be read leaves the call's outcome unknown (the
     * request may well have taken effect), so it is {@link ErrorClass#AMBIGUOUS}: the caller
     * reconciles against the repository instead of sending again.
     */
    static Document xml(byte[] body) {
        try {
            return SafeXml.parse(body);
        } catch (SafeXml.MalformedXmlException e) {
            throw new DepositTargetException(ErrorClass.AMBIGUOUS, 0,
                    "the repository's answer is not readable XML: " + e.getMessage(), e);
        }
    }

    static ServiceDescription parseServiceDocument(byte[] xml) {
        Element root = xml(xml).getDocumentElement();
        List<CollectionInfo> cols = new ArrayList<>();
        for (Element c : SafeXml.descendants(root, APP, "collection")) {
            Set<String> accepts = new LinkedHashSet<>();
            for (Element p : SafeXml.children(c, SWORD, "acceptPackaging")) {
                accepts.add(p.getTextContent().trim());
            }
            boolean mediation = "true".equalsIgnoreCase(text(c, SWORD, "mediation"));
            cols.add(new CollectionInfo(URI.create(c.getAttribute("href")), text(c, ATOM, "title"), accepts, mediation));
        }
        return new ServiceDescription(cols);
    }

    /**
     * Reads the IRIs from a deposit receipt. DSpace lists two {@code edit-media} links: the EM-IRI
     * itself and an Atom-feed view of it ({@code ….atom}); the EM-IRI is the one that is not a feed.
     * The ORE Statement is preferred over the Atom one.
     */
    static DepositHandle parseReceipt(byte[] xml) {
        Element root = xml(xml).getDocumentElement();
        URI edit = null;
        URI editMedia = null;
        URI atomStatement = null;
        URI oreStatement = null;
        for (Element l : SafeXml.children(root, ATOM, "link")) {
            String rel = l.getAttribute("rel");
            String type = l.getAttribute("type");
            URI href = URI.create(l.getAttribute("href"));
            switch (rel) {
                case "edit" -> edit = edit == null ? href : edit;
                case "edit-media" -> {
                    if (!type.contains("atom+xml") && editMedia == null) {
                        editMedia = href;
                    }
                }
                case STATEMENT_REL -> {
                    if (type.contains("rdf+xml")) {
                        oreStatement = href;
                    } else if (type.contains("atom+xml")) {
                        atomStatement = href;
                    }
                }
                default -> { }
            }
        }
        URI statement = oreStatement != null ? oreStatement : atomStatement;
        if (edit == null || editMedia == null || statement == null) {
            throw new DepositTargetException(ErrorClass.AMBIGUOUS, 201,
                    "deposit receipt lacks an Edit-IRI, EM-IRI or Statement IRI");
        }
        return new DepositHandle(edit, editMedia, statement);
    }

    record OreStatement(String stateUri, List<String> fileNames) {
    }

    static OreStatement parseOreStatement(byte[] xml) {
        Element root = xml(xml).getDocumentElement();
        String state = null;
        for (Element s : SafeXml.descendants(root, SWORD, "state")) {
            String about = s.getAttributeNS(RDF, "resource");
            if (about.isEmpty()) {
                for (Element d : SafeXml.children(s, RDF, "Description")) {
                    about = d.getAttributeNS(RDF, "about");
                }
            }
            if (!about.isEmpty()) {
                state = about;
                break;
            }
        }
        List<String> files = new ArrayList<>();
        Map<String, Boolean> seen = new LinkedHashMap<>();
        for (Element a : SafeXml.descendants(root, ORE, "aggregates")) {
            String uri = a.getAttributeNS(RDF, "resource");
            if (uri.isEmpty()) {
                for (Element r : SafeXml.children(a, ORE, "AggregatedResource")) {
                    uri = r.getAttributeNS(RDF, "about");
                }
            }
            if (!uri.isEmpty() && seen.putIfAbsent(uri, true) == null) {
                String path = URI.create(uri).getPath(); // percent-decoded; '+' stays '+'
                files.add(path.substring(path.lastIndexOf('/') + 1));
            }
        }
        return new OreStatement(state, files);
    }

    private static String text(Element parent, String ns, String local) {
        List<Element> els = SafeXml.children(parent, ns, local);
        return els.isEmpty() ? "" : els.get(0).getTextContent().trim();
    }
}
