package org.shareok.deposit.vivo;

/** One bound value from a SPARQL SELECT result (W3C SPARQL 1.1 JSON results format). */
public record RdfTerm(Kind kind, String value, String lang, String datatype) {

    public enum Kind { URI, LITERAL, BNODE }

    public static RdfTerm uri(String v) {
        return new RdfTerm(Kind.URI, v, null, null);
    }

    public static RdfTerm literal(String v, String lang, String datatype) {
        return new RdfTerm(Kind.LITERAL, v, lang, datatype);
    }
}
