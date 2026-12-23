package org.shareok.deposit.vivo;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Writes the SHAREOK link back to a VIVO publication ("write-back of the handle").
 *
 * <p>The link is VIVO's own "web page" structure, exactly as its editor
 * (AddEditWebpageFormGenerator) writes it, so VIVO shows it on the publication page
 * (individual-webpage.ftl) and people can edit or remove it there:
 * <pre>
 *   pub obo:ARG_2000028 vcard .  vcard obo:ARG_2000029 pub .  vcard a vcard:Kind .
 *   vcard vcard:hasURL link .  link a vcard:URL ;  vcard:url "…"^^xsd:anyURI ;  rdfs:label "…" ;  vivo:rank N .
 * </pre>
 * An existing vCard of the publication is reused; otherwise one is created. The new nodes get
 * fixed URIs derived from the publication and the address ({@code …-shareok-vcard},
 * {@code …-shareok-url-<hash of the address>}), and an
 * existing link with the same address counts as done, so repeating the write-back never adds a
 * second link, and a link someone already added by hand is respected.
 */
@Component
public class VivoLinkWriter {

    static final String KB2 = "http://vitro.mannlib.cornell.edu/default/vitro-kb-2";
    private static final Pattern SAFE_URL = Pattern.compile("https?://[A-Za-z0-9._~:/?#\\[\\]@!$&'()*+,;=%-]+");

    public enum Outcome { LINKED, ALREADY_LINKED, NOT_A_PUBLICATION }

    private final ObjectProvider<SparqlClient> client;
    private final VivoProperties props;

    public VivoLinkWriter(ObjectProvider<SparqlClient> client, ObjectProvider<VivoProperties> props) {
        this.client = client;
        this.props = props.getIfAvailable();
    }

    public boolean isConfigured() {
        return props != null && props.namespace() != null && client.getIfAvailable() != null;
    }

    /** The configured label, else "Full text in" the repository the item is in. */
    public String linkLabel(String repositoryName) {
        return props.linkLabel() != null ? props.linkLabel() : "Full text in " + repositoryName;
    }

    /**
     * Adds {@code url} as a "web page" of the publication, labelled {@link #linkLabel(String)}.
     *
     * @throws VivoIri.InvalidPublicationUriException if the URI is not in VIVO's namespace
     * @throws VivoReadException if VIVO could not be asked or updated (classified)
     */
    public Outcome writeLink(String publicationUri, String url, String repositoryName) {
        String label = linkLabel(repositoryName);
        if (!isConfigured()) {
            throw new VivoNotConfiguredException();
        }
        VivoIri pub = VivoIri.parse(publicationUri, props.namespace());
        if (url == null || !SAFE_URL.matcher(url).matches()) {
            throw new IllegalArgumentException("not a plain http(s) URL: " + url);
        }
        SparqlClient sparql = client.getObject();
        List<Map<String, RdfTerm>> rows = sparql.select(bind("""
                SELECT ?isDocument ?vcard ?link ?url ?rank WHERE {
                  VALUES ?pub { $PUB$ }
                  OPTIONAL { ?pub a bibo:Document . BIND(true AS ?isDocument) }
                  OPTIONAL { ?pub obo:ARG_2000028 ?vcard .
                             OPTIONAL { ?vcard vcard:hasURL ?link .
                                        OPTIONAL { ?link vcard:url ?url }
                                        OPTIONAL { ?link vivo:rank ?rank } } }
                }""", pub));
        if (rows.stream().noneMatch(r -> r.containsKey("isDocument"))) {
            return Outcome.NOT_A_PUBLICATION;
        }
        if (rows.stream().anyMatch(r -> r.containsKey("url") && url.equals(r.get("url").value().strip()))) {
            return Outcome.ALREADY_LINKED;
        }
        Optional<String> existingVcard = rows.stream().filter(r -> r.containsKey("vcard"))
                .map(r -> r.get("vcard").value()).sorted().findFirst();
        int rank = rows.stream().filter(r -> r.containsKey("rank")).mapToInt(r -> intOr(r.get("rank").value(), 0))
                .max().orElse(0) + 1;

        String vcard = existingVcard.map(v -> "<" + validatedIri(v) + ">").orElse("<" + pub + "-shareok-vcard>");
        // One link node per address: a later deposit of the same publication (new handle) gets its
        // own link instead of a second vcard:url on the first one.
        String link = "<" + pub + "-shareok-url-" + shortHash(url) + ">";
        StringBuilder triples = new StringBuilder();
        if (existingVcard.isEmpty()) {
            triples.append(pub.toSparql()).append(" obo:ARG_2000028 ").append(vcard).append(" .\n")
                    .append(vcard).append(" obo:ARG_2000029 ").append(pub.toSparql()).append(" .\n")
                    .append(vcard).append(" a vcard:Kind .\n");
        }
        triples.append(vcard).append(" vcard:hasURL ").append(link).append(" .\n")
                .append(link).append(" a vcard:URL ;\n")
                .append("    vcard:url ").append(literal(url)).append("^^xsd:anyURI ;\n")
                .append("    rdfs:label ").append(literal(label)).append(" ;\n")
                .append("    vivo:rank ").append(rank).append(" .\n");
        sparql.update(PREFIXES + "INSERT DATA { GRAPH <" + KB2 + "> {\n" + triples + "} }");
        return Outcome.LINKED;
    }

    private static final String PREFIXES = """
            PREFIX rdfs:  <http://www.w3.org/2000/01/rdf-schema#>
            PREFIX xsd:   <http://www.w3.org/2001/XMLSchema#>
            PREFIX bibo:  <http://purl.org/ontology/bibo/>
            PREFIX vivo:  <http://vivoweb.org/ontology/core#>
            PREFIX obo:   <http://purl.obolibrary.org/obo/>
            PREFIX vcard: <http://www.w3.org/2006/vcard/ns#>
            """;

    private static String bind(String query, VivoIri pub) {
        return VivoQueries.bind(PREFIXES + query, pub);
    }

    /** A vCard URI read back from VIVO, checked before it is put into an update. */
    private static String validatedIri(String iri) {
        if (!iri.matches("https?://[^\\s<>\"{}|\\\\^`]+")) {
            throw new IllegalStateException("unexpected vCard URI from VIVO: " + iri);
        }
        return iri;
    }

    /** A SPARQL string literal with every character that could end it escaped. */
    static String literal(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '\\' -> b.append("\\\\");
                case '"' -> b.append("\\\"");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> b.append(c);
            }
        }
        return b.append('"').toString();
    }

    /** First 12 hex digits of the SHA-256 of the address: stable, and safe in a VIVO local name. */
    static String shortHash(String s) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d).substring(0, 12);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static int intOr(String s, int fallback) {
        try {
            return Integer.parseInt(s.strip());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
