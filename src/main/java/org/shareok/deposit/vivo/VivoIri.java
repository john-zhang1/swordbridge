package org.shareok.deposit.vivo;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.regex.Pattern;

/**
 * A publication IRI that has been checked and is safe to place in a SPARQL query
 * ("validate the URI belongs to the configured VIVO namespace before querying"; "bind with VALUES,
 * never by string concatenation").
 *
 * <p>The only way into a query is {@link #toSparql()}, and the only way to get an instance is
 * {@link #parse}: the IRI must be absolute, sit directly inside the VIVO namespace, and its local
 * name may contain only letters, digits, {@code - _ .}. VIVO mints names like {@code n12345}, so
 * this rejects nothing real, and no character that could close the IRI or start new SPARQL syntax
 * ({@code > } { ; # space} and so on) can ever reach the query text.
 */
public final class VivoIri {

    private static final Pattern LOCAL_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,199}");

    private final String iri;

    private VivoIri(String iri) {
        this.iri = iri;
    }

    public static VivoIri parse(String candidate, String namespace) {
        if (namespace == null || !(namespace.endsWith("/") || namespace.endsWith("#"))) {
            throw new IllegalStateException("deposit.vivo.namespace must end with / or #");
        }
        if (candidate == null) {
            throw new InvalidPublicationUriException("no publication URI given");
        }
        String c = candidate.strip();
        if (!c.startsWith(namespace)) {
            throw new InvalidPublicationUriException("not a publication in this VIVO: " + abbreviate(c));
        }
        String local = c.substring(namespace.length());
        if (!LOCAL_NAME.matcher(local).matches()) {
            throw new InvalidPublicationUriException("malformed VIVO individual URI: " + abbreviate(c));
        }
        try {
            URI u = new URI(c);
            if (!u.isAbsolute() || !("http".equals(u.getScheme()) || "https".equals(u.getScheme()))) {
                throw new InvalidPublicationUriException("not an http(s) URI: " + abbreviate(c));
            }
        } catch (URISyntaxException e) {
            throw new InvalidPublicationUriException("malformed URI: " + abbreviate(c));
        }
        return new VivoIri(c);
    }

    /** The IRI in SPARQL syntax, {@code <…>}. Safe by construction (see class javadoc). */
    public String toSparql() {
        return "<" + iri + ">";
    }

    @Override
    public String toString() {
        return iri;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof VivoIri v && v.iri.equals(iri);
    }

    @Override
    public int hashCode() {
        return iri.hashCode();
    }

    private static String abbreviate(String s) {
        return s.length() > 120 ? s.substring(0, 120) + "…" : s;
    }

    public static class InvalidPublicationUriException extends IllegalArgumentException {
        public InvalidPublicationUriException(String message) {
            super(message);
        }
    }
}
