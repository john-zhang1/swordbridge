package org.shareok.deposit.target;

import java.util.List;

/**
 * Metadata in a target's own vocabulary, as an ordered list of (namespace, term, value).
 * Order matters: repeated terms such as dcterms:creator keep author order.
 */
public record TargetMetadata(List<Field> fields) {

    public static final String DCTERMS = "http://purl.org/dc/terms/";

    public TargetMetadata {
        fields = List.copyOf(fields);
    }

    public List<String> values(String term) {
        return fields.stream().filter(f -> f.term().equals(term)).map(Field::value).toList();
    }

    public String first(String term) {
        return values(term).stream().findFirst().orElse(null);
    }

    public record Field(String namespace, String term, String value) {
    }
}
