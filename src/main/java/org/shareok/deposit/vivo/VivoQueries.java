package org.shareok.deposit.vivo;

/**
 * The connector's SPARQL. Each query has exactly one {@code $PUB$} slot, filled only by
 * {@link #bind}, which takes a {@link VivoIri} (validated) and puts it in a {@code VALUES} clause.
 * Three small queries rather than one: authors and subjects in one query would multiply rows
 * (50 authors x 10 keywords = 500 rows).
 *
 * <p>Ontology patterns follow VIVO 1.16's own editors (AddAuthorsToInformationResourceGenerator):
 * an Authorship relates the publication and an agent, which is a foaf:Person (names on its
 * obo:ARG_2000028 vCard), a vcard:Individual (name-only author, names on the vCard itself) or a
 * foaf:Organization (label only).
 */
final class VivoQueries {

    static final String SLOT = "$PUB$";

    private static final String PREFIXES = """
            PREFIX rdf:   <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
            PREFIX rdfs:  <http://www.w3.org/2000/01/rdf-schema#>
            PREFIX bibo:  <http://purl.org/ontology/bibo/>
            PREFIX vivo:  <http://vivoweb.org/ontology/core#>
            PREFIX vitro: <http://vitro.mannlib.cornell.edu/ns/vitro/0.7#>
            PREFIX foaf:  <http://xmlns.com/foaf/0.1/>
            PREFIX obo:   <http://purl.obolibrary.org/obo/>
            PREFIX vcard: <http://www.w3.org/2006/vcard/ns#>
            """;

    /** Title, identifiers, date, venue and types. One row per combination of multi-valued fields. */
    static final String CORE = PREFIXES + """
            SELECT ?isDocument ?title ?doi ?abstract ?dateTime ?precision ?venueLabel ?issn ?eissn ?type
                   ?volume ?issue ?pageStart ?pageEnd
            WHERE {
              VALUES ?pub { $PUB$ }
              OPTIONAL { ?pub a bibo:Document . BIND(true AS ?isDocument) }
              OPTIONAL { ?pub rdfs:label ?title }
              OPTIONAL { ?pub bibo:doi ?doi }
              OPTIONAL { ?pub bibo:abstract ?abstract }
              OPTIONAL { ?pub vivo:dateTimeValue ?dtv . ?dtv vivo:dateTime ?dateTime .
                         OPTIONAL { ?dtv vivo:dateTimePrecision ?precision } }
              OPTIONAL { ?pub vivo:hasPublicationVenue ?venue .
                         OPTIONAL { ?venue rdfs:label ?venueLabel }
                         OPTIONAL { ?venue bibo:issn ?issn }
                         OPTIONAL { ?venue bibo:eissn ?eissn } }
              OPTIONAL { ?pub vitro:mostSpecificType ?type }
              OPTIONAL { ?pub bibo:volume ?volume }
              OPTIONAL { ?pub bibo:issue ?issue }
              OPTIONAL { ?pub bibo:pageStart ?pageStart }
              OPTIONAL { ?pub bibo:pageEnd ?pageEnd }
            }
            LIMIT 1000
            """;

    /** One or more rows per authorship (several when a name or label has variants). */
    static final String AUTHORS = PREFIXES + """
            SELECT ?authorship ?rank ?agent ?agentType ?label ?given ?middle ?family ?orcid
            WHERE {
              VALUES ?pub { $PUB$ }
              ?pub vivo:relatedBy ?authorship .
              ?authorship a vivo:Authorship ;
                          vivo:relates ?agent .
              FILTER (?agent != ?pub)
              OPTIONAL { ?authorship vivo:rank ?rank }
              OPTIONAL { ?agent rdfs:label ?label }
              OPTIONAL { VALUES ?agentType { foaf:Person foaf:Organization vcard:Individual }
                         ?agent a ?agentType }
              OPTIONAL {
                { ?agent obo:ARG_2000028 ?card . ?card vcard:hasName ?name }
                UNION
                { ?agent vcard:hasName ?name }
                OPTIONAL { ?name vcard:givenName ?given }
                OPTIONAL { ?name vivo:middleName ?middle }
                OPTIONAL { ?name vcard:familyName ?family }
              }
              OPTIONAL { ?agent vivo:orcidId ?orcid }
            }
            LIMIT 5000
            """;

    /**
     * Emails of the publication's person authors, from their vCard, as VIVO's editors write them
     * (person obo:ARG_2000028 vcard:Individual; vcard:hasEmail vcard:Email; vcard:email "x@y").
     * A separate query, so names and emails don't multiply each other's rows.
     */
    static final String AUTHOR_EMAILS = PREFIXES + """
            SELECT ?agent ?email
            WHERE {
              VALUES ?pub { $PUB$ }
              ?pub vivo:relatedBy ?authorship .
              ?authorship a vivo:Authorship ;
                          vivo:relates ?agent .
              ?agent a foaf:Person ;
                     obo:ARG_2000028 ?card .
              ?card vcard:hasEmail ?e .
              ?e vcard:email ?email .
            }
            LIMIT 1000
            """;

    /**
     * Free-text keywords and the labels of linked subject areas. Sorted in Java, not with ORDER BY:
     * SPARQL leaves the order of plain vs language-tagged literals to the implementation.
     */
    static final String SUBJECTS = PREFIXES + """
            SELECT ?value
            WHERE {
              VALUES ?pub { $PUB$ }
              { ?pub vivo:freetextKeyword ?value }
              UNION
              { ?pub vivo:hasSubjectArea ?area . ?area rdfs:label ?value }
            }
            LIMIT 1000
            """;

    private VivoQueries() {
    }

    static String bind(String template, VivoIri pub) {
        int first = template.indexOf(SLOT);
        if (first < 0 || template.indexOf(SLOT, first + 1) >= 0) {
            throw new IllegalStateException("query template must contain exactly one " + SLOT);
        }
        return template.replace(SLOT, pub.toSparql());
    }
}
