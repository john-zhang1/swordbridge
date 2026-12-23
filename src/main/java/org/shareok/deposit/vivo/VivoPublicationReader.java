package org.shareok.deposit.vivo;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.shareok.deposit.domain.PublicationRecord;
import org.shareok.deposit.domain.PublicationRecord.Contributor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Builds a {@link PublicationRecord} from VIVO ("Extraction"). The record is a
 * starting point: the depositor reviews and can correct every field in the wizard.
 */
@Component
public class VivoPublicationReader {

    static final String VIVO = "http://vivoweb.org/ontology/core#";
    static final String FOAF_PERSON = "http://xmlns.com/foaf/0.1/Person";
    static final String FOAF_ORGANIZATION = "http://xmlns.com/foaf/0.1/Organization";
    private static final Set<String> GENERIC_TYPES = Set.of("http://purl.org/ontology/bibo/Document",
            "http://www.w3.org/2002/07/owl#Thing");
    private static final Pattern ORCID = Pattern.compile("(\\d{4}-\\d{4}-\\d{4}-\\d{3}[\\dX])$");

    private final ObjectProvider<SparqlClient> client;
    private final VivoProperties props;

    public VivoPublicationReader(ObjectProvider<SparqlClient> client, ObjectProvider<VivoProperties> props) {
        this.client = client;
        this.props = props.getIfAvailable();
    }

    /** True when a VIVO endpoint and namespace are configured. */
    public boolean isConfigured() {
        return props != null && props.namespace() != null && client.getIfAvailable() != null;
    }

    public VivoIri validate(String publicationUri) {
        requireConfigured();
        return VivoIri.parse(publicationUri, props.namespace());
    }

    public VivoPublication read(String publicationUri) {
        VivoIri pub = validate(publicationUri);
        SparqlClient sparql = client.getObject();

        List<Map<String, RdfTerm>> core = sparql.select(VivoQueries.bind(VivoQueries.CORE, pub));
        boolean isDocument = core.stream().anyMatch(r -> r.containsKey("isDocument"));
        String title = pick(core, "title");
        if (!isDocument) {
            throw new PublicationNotFoundException(title == null
                    ? "VIVO has no record " + pub
                    : "VIVO record " + pub + " (" + title + ") is not a publication");
        }
        List<Contributor> authors = new ArrayList<>();
        List<String> personUris = new ArrayList<>();
        Map<String, String> orcids = new java.util.HashMap<>();
        readAuthors(sparql.select(VivoQueries.bind(VivoQueries.AUTHORS, pub)), authors, personUris, orcids);
        Map<String, Set<String>> emails = new java.util.HashMap<>();
        for (Map<String, RdfTerm> row : sparql.select(VivoQueries.bind(VivoQueries.AUTHOR_EMAILS, pub))) {
            String agent = value(row, "agent");
            String email = value(row, "email");
            if (agent != null && email != null && !email.isBlank()) {
                emails.computeIfAbsent(agent, k -> new java.util.HashSet<>())
                        .add(email.strip().replaceFirst("(?i)^mailto:", "").toLowerCase(java.util.Locale.ROOT));
            }
        }
        List<VivoPublication.Author> people = personUris.stream().map(p -> new VivoPublication.Author(p,
                orcids.get(p), emails.getOrDefault(p, Set.of()))).toList();

        Set<String> subjects = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (Map<String, RdfTerm> row : sparql.select(VivoQueries.bind(VivoQueries.SUBJECTS, pub))) {
            RdfTerm v = row.get("value");
            if (v != null && preferredLanguage(v) && !v.value().isBlank()) {
                subjects.add(v.value().strip());
            }
        }

        String issn = pick(core, "issn");
        PublicationRecord record = new PublicationRecord(
                pub.toString(),
                title,
                authors,
                pick(core, "doi"),
                date(pick(core, "dateTime"), pickUri(core, "precision")),
                pick(core, "abstract"),
                pick(core, "venueLabel"),
                issn != null ? issn : pick(core, "eissn"),
                List.copyOf(subjects),
                mostSpecificType(core),
                null,   // rights: chosen by the depositor in the wizard
                null,
                pick(core, "volume"),
                pick(core, "issue"),
                pick(core, "pageStart"),
                pick(core, "pageEnd"));
        return new VivoPublication(pub, record, people);
    }

    // ---------------------------------------------------------------- authors

    private static final class Author {
        String agent;
        Integer rank;
        String type;
        RdfTerm label;
        RdfTerm given;
        RdfTerm middle;
        RdfTerm family;
        String orcid;
    }

    private static void readAuthors(List<Map<String, RdfTerm>> rows, List<Contributor> out, List<String> persons,
                                    Map<String, String> orcids) {
        Map<String, Author> byAuthorship = new LinkedHashMap<>();
        for (Map<String, RdfTerm> row : rows) {
            String key = value(row, "authorship");
            Author a = byAuthorship.computeIfAbsent(key, k -> new Author());
            a.agent = a.agent != null ? a.agent : value(row, "agent");
            Integer rank = intValue(row.get("rank"));
            if (rank != null && (a.rank == null || rank < a.rank)) {
                a.rank = rank;
            }
            String type = value(row, "agentType");
            if (type != null && (a.type == null || FOAF_PERSON.equals(type))) {
                a.type = type; // if an agent carries several of the types, Person wins
            }
            a.label = better(a.label, row.get("label"));
            a.given = better(a.given, row.get("given"));
            a.middle = better(a.middle, row.get("middle"));
            a.family = better(a.family, row.get("family"));
            if (a.orcid == null && row.get("orcid") != null) {
                Matcher m = ORCID.matcher(row.get("orcid").value().strip());
                a.orcid = m.find() ? m.group(1) : null;
            }
        }
        // One agent can appear in two authorships by mistake; keep its best-ranked one.
        Map<String, Author> byAgent = new LinkedHashMap<>();
        for (Author a : byAuthorship.values()) {
            Author seen = byAgent.get(a.agent);
            if (seen == null || rankOrMax(a) < rankOrMax(seen)) {
                byAgent.put(a.agent, a);
            }
        }
        List<Author> sorted = new ArrayList<>(byAgent.values());
        sorted.sort(Comparator.comparingInt(VivoPublicationReader::rankOrMax)
                .thenComparing(a -> Objects.toString(text(a.family != null ? a.family : a.label), "")));
        for (Author a : sorted) {
            Contributor c = contributor(a);
            if (c != null) {
                out.add(c);
                if (FOAF_PERSON.equals(a.type)) {
                    persons.add(a.agent);
                    if (a.orcid != null) {
                        orcids.put(a.agent, a.orcid);
                    }
                }
            }
        }
    }

    private static Contributor contributor(Author a) {
        String label = text(a.label);
        if (FOAF_ORGANIZATION.equals(a.type)) {
            return label == null ? null : new Contributor(label.strip(), null, null);
        }
        String family = text(a.family);
        String given = text(a.given);
        String middle = text(a.middle);
        if (family == null && label != null) {
            // VIVO labels people "Family, Given"; split at the first comma.
            int comma = label.indexOf(',');
            family = comma < 0 ? label : label.substring(0, comma);
            given = given != null ? given : comma < 0 ? null : label.substring(comma + 1);
        }
        if (family == null || family.isBlank()) {
            return null;
        }
        String fullGiven = given == null ? null
                : middle == null ? given.strip() : (given.strip() + " " + middle.strip());
        return new Contributor(family.strip(), fullGiven == null || fullGiven.isBlank() ? null : fullGiven, a.orcid);
    }

    private static int rankOrMax(Author a) {
        return a.rank == null ? Integer.MAX_VALUE : a.rank;
    }

    // ---------------------------------------------------------------- dates and types

    /** Truncates a VIVO xsd:dateTime to its stated precision; no precision means the full date. */
    static String date(String dateTime, String precision) {
        if (dateTime == null || dateTime.length() < 4) {
            return null;
        }
        String p = precision == null ? "" : precision.substring(precision.lastIndexOf('#') + 1);
        int len = switch (p) {
            case "yearPrecision" -> 4;
            case "yearMonthPrecision" -> 7;
            default -> 10;
        };
        return dateTime.length() >= len ? dateTime.substring(0, len) : dateTime;
    }

    private static String mostSpecificType(List<Map<String, RdfTerm>> rows) {
        TreeSet<String> types = new TreeSet<>();
        for (Map<String, RdfTerm> r : rows) {
            String t = value(r, "type");
            if (t != null && !GENERIC_TYPES.contains(t)) {
                types.add(t);
            }
        }
        return types.isEmpty() ? null : types.first();
    }

    // ---------------------------------------------------------------- literal selection

    /** English or untagged literals win over other languages; otherwise the first value seen. */
    private static String pick(List<Map<String, RdfTerm>> rows, String var) {
        String fallback = null;
        for (Map<String, RdfTerm> r : rows) {
            RdfTerm t = r.get(var);
            if (t == null || t.value().isBlank()) {
                continue;
            }
            if (preferredLanguage(t)) {
                return t.value().strip();
            }
            fallback = fallback == null ? t.value().strip() : fallback;
        }
        return fallback;
    }

    private static String pickUri(List<Map<String, RdfTerm>> rows, String var) {
        return rows.stream().map(r -> r.get(var)).filter(Objects::nonNull).map(RdfTerm::value).findFirst().orElse(null);
    }

    /** Keeps the first value seen, unless a later one is in the preferred language and it was not. */
    private static RdfTerm better(RdfTerm current, RdfTerm candidate) {
        if (candidate == null || candidate.value().isBlank()) {
            return current;
        }
        if (current == null || (!preferredLanguage(current) && preferredLanguage(candidate))) {
            return candidate;
        }
        return current;
    }

    private static String text(RdfTerm t) {
        return t == null ? null : t.value();
    }

    private static boolean preferredLanguage(RdfTerm t) {
        return t.lang() == null || t.lang().isEmpty() || t.lang().toLowerCase().startsWith("en");
    }

    private static String value(Map<String, RdfTerm> row, String var) {
        RdfTerm t = row.get(var);
        return t == null ? null : t.value();
    }

    private static Integer intValue(RdfTerm t) {
        if (t == null) {
            return null;
        }
        try {
            return Integer.valueOf(t.value().strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void requireConfigured() {
        if (!isConfigured()) {
            throw new VivoNotConfiguredException();
        }
    }
}
