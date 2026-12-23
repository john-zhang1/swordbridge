package org.shareok.deposit.crosswalk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.shareok.deposit.domain.Doi;
import org.shareok.deposit.domain.PublicationRecord;
import org.shareok.deposit.target.TargetMetadata;
import org.shareok.deposit.target.TargetMetadata.Field;

/**
 * A crosswalk defined in YAML (see {@code crosswalks/dspace-dc.yaml}): which record field goes to
 * which term, in what order, plus a type lookup table. Values are normalised on the way:
 * DOIs to {@code https://doi.org/10.…}, whitespace collapsed, empty values and duplicate subjects
 * dropped.
 */
public final class YamlCrosswalk implements MetadataCrosswalk {

    private static final Set<String> KNOWN_FIELDS = Set.of("title", "contributors", "issued", "doi", "abstractText",
            "venue", "issn", "subjects", "type", "rights", "rightsUri", "sourceUri", "volume", "issue", "pageStart", "pageEnd");

    private final String namespace;
    private final LinkedHashMap<String, String> fields;
    private final Map<String, String> types;

    record Spec(String namespace, LinkedHashMap<String, String> fields, List<String> unmapped,
                Map<String, String> types) {
    }

    private YamlCrosswalk(Spec spec) {
        this.namespace = spec.namespace();
        this.fields = spec.fields();
        this.types = spec.types() == null ? Map.of() : Map.copyOf(spec.types());
        for (String f : fields.keySet()) {
            if (!KNOWN_FIELDS.contains(f)) {
                throw new IllegalArgumentException("crosswalk maps unknown record field: " + f);
            }
        }
    }

    /** Loads {@code crosswalks/<name>.yaml} from the classpath. */
    public static YamlCrosswalk load(String name) {
        String path = "crosswalks/" + name + ".yaml";
        try (InputStream in = YamlCrosswalk.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalArgumentException("no crosswalk " + path);
            }
            return new YamlCrosswalk(new ObjectMapper(new YAMLFactory()).readValue(in, Spec.class));
        } catch (IOException e) {
            throw new IllegalStateException("cannot read crosswalk " + path, e);
        }
    }

    @Override
    public TargetMetadata map(PublicationRecord r) {
        List<Field> out = new ArrayList<>();
        fields.forEach((field, term) -> {
            for (String v : values(r, field)) {
                String clean = v == null ? null : v.strip().replaceAll("\\s+", " ");
                if (clean != null && !clean.isEmpty()) {
                    out.add(new Field(namespace, term, clean));
                }
            }
        });
        return new TargetMetadata(out);
    }

    private List<String> values(PublicationRecord r, String field) {
        return switch (field) {
            case "title" -> single(r.title());
            case "contributors" -> r.contributors().stream().map(PublicationRecord.Contributor::displayName).toList();
            case "issued" -> single(r.issued());
            case "doi" -> single(normalizeDoi(r.doi()));
            case "abstractText" -> single(r.abstractText());
            case "venue" -> single(r.venue());
            case "issn" -> single(r.issn());
            case "subjects" -> List.copyOf(new LinkedHashSet<>(r.subjects()));
            case "type" -> single(r.type() == null ? null : types.get(r.type()));
            case "rights" -> single(r.rights());
            case "rightsUri" -> single(r.rightsUri());
            case "sourceUri" -> single(r.sourceUri());
            case "volume" -> single(r.volume());
            case "issue" -> single(r.issue());
            case "pageStart" -> single(r.pageStart());
            case "pageEnd" -> single(r.pageEnd());
            default -> throw new IllegalStateException(field);
        };
    }

    private static List<String> single(String v) {
        return v == null ? List.of() : List.of(v);
    }

    /** {@code doi:10.1/x}, {@code https://dx.doi.org/10.1/x}, {@code 10.1/x} -> {@code https://doi.org/10.1/x}. */
    public static String normalizeDoi(String doi) {
        return Doi.url(doi);
    }
}
