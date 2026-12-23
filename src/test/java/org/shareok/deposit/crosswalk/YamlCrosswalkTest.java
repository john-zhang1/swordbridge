package org.shareok.deposit.crosswalk;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.shareok.deposit.domain.PublicationRecord;
import org.shareok.deposit.domain.PublicationRecord.Contributor;
import org.shareok.deposit.target.TargetMetadata;

class YamlCrosswalkTest {

    private final MetadataCrosswalk cw = YamlCrosswalk.load("dspace-dc");

    private static PublicationRecord record(String doi, String type) {
        return new PublicationRecord("https://vivo.example.edu/individual/n1", "  A   title ",
                List.of(new Contributor("Depositor", "Jane", null), new Contributor("李", "伟", null),
                        new Contributor("Mononym", null, null)),
                doi, "2026-03-15", "Abstract", "Journal of Things", "1234-5678",
                List.of("SWORD", "Repositories", "SWORD"), type, "CC BY 4.0", "https://creativecommons.org/licenses/by/4.0/");
    }

    @Test
    void mapsToDctermsInOrder() {
        TargetMetadata md = cw.map(record("10.1234/x", "http://purl.org/ontology/bibo/AcademicArticle"));
        assertThat(md.fields()).extracting(TargetMetadata.Field::term).containsExactly(
                "title", "creator", "creator", "creator", "issued", "identifier", "abstract", "isPartOf",
                "subject", "subject", "type", "rights", "source");
        assertThat(md.first("title")).isEqualTo("A title");
        assertThat(md.values("creator")).containsExactly("Depositor, Jane", "李, 伟", "Mononym");
        assertThat(md.values("subject")).containsExactly("SWORD", "Repositories");
        assertThat(md.first("type")).isEqualTo("Article");
        assertThat(md.first("identifier")).isEqualTo("https://doi.org/10.1234/x");
        assertThat(md.fields()).allMatch(f -> f.namespace().equals(TargetMetadata.DCTERMS));
    }

    @Test
    void citationPartsGoToTheirMappedTerms() {
        PublicationRecord r = record("10.1234/x", null).withDetails("T", "10.1234/x", "2026", null, null, List.of(),
                "12", "3", "45", "67");
        TargetMetadata md = cw.map(r);
        assertThat(md.first("volume")).isEqualTo("12");
        assertThat(md.first("issue")).isEqualTo("3");
        assertThat(md.first("pageStart")).isEqualTo("45");
        assertThat(md.first("pageEnd")).isEqualTo("67");
        assertThat(cw.map(record(null, null)).values("volume")).as("absent when not given").isEmpty();
    }

    @Test
    void unmappedFieldsAreNotSent() {
        TargetMetadata md = cw.map(record("10.1234/x", null));
        assertThat(md.fields()).noneMatch(f -> f.value().equals("1234-5678"));
        assertThat(md.fields()).noneMatch(f -> f.value().contains("creativecommons"));
    }

    @Test
    void unknownTypeIsLeftForTheReviewer() {
        assertThat(cw.map(record(null, "http://example.org/Unknown")).values("type")).isEmpty();
    }

    @Test
    void normalisesDoiForms() {
        assertThat(YamlCrosswalk.normalizeDoi("doi:10.1/AbC")).isEqualTo("https://doi.org/10.1/AbC");
        assertThat(YamlCrosswalk.normalizeDoi("https://dx.doi.org/10.1/x")).isEqualTo("https://doi.org/10.1/x");
        assertThat(YamlCrosswalk.normalizeDoi("HTTP://DOI.ORG/10.1/x")).isEqualTo("https://doi.org/10.1/x");
        assertThat(YamlCrosswalk.normalizeDoi(" 10.1/x ")).isEqualTo("https://doi.org/10.1/x");
        assertThat(YamlCrosswalk.normalizeDoi("not a doi")).isNull();
        assertThat(YamlCrosswalk.normalizeDoi(null)).isNull();
    }
}
