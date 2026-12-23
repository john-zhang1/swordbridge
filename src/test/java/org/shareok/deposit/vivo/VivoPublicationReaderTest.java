package org.shareok.deposit.vivo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shareok.deposit.crosswalk.YamlCrosswalk;
import org.shareok.deposit.domain.PublicationRecord;
import org.shareok.deposit.domain.PublicationRecord.Contributor;
import org.shareok.deposit.target.TargetMetadata;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** The reader's real SPARQL, executed by Jena against VIVO-shaped data. */
class VivoPublicationReaderTest {

    static final String NS = "https://vivo.example.edu/individual/";
    JenaSparqlClient sparql;
    VivoPublicationReader reader;

    @BeforeEach
    void setUp() {
        sparql = new JenaSparqlClient("/fixtures/vivo-sample.ttl");
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("sparql", sparql);
        beans.addBean("props", new VivoProperties(URI.create("https://vivo.example.edu/"), NS, "file:x", null));
        ObjectProvider<SparqlClient> client = beans.getBeanProvider(SparqlClient.class);
        reader = new VivoPublicationReader(client, beans.getBeanProvider(VivoProperties.class));
    }

    @Test
    void readsAFullArticle() {
        VivoPublication p = reader.read(NS + "n100");
        PublicationRecord r = p.record();

        assertThat(r.sourceUri()).isEqualTo(NS + "n100");
        assertThat(r.title()).isEqualTo("Quantum dots in soil");
        assertThat(r.doi()).isEqualTo("10.1234/QD.2026.7");
        assertThat(r.abstractText()).isEqualTo("We measure <things> & stuff.");
        assertThat(r.issued()).as("year-month precision").isEqualTo("2026-03");
        assertThat(r.venue()).isEqualTo("Journal of Soil Physics");
        assertThat(r.issn()).isEqualTo("1234-5678");
        assertThat(r.type()).isEqualTo("http://purl.org/ontology/bibo/AcademicArticle");
        assertThat(r.subjects()).as("English labels only, deduplicated, sorted")
                .containsExactly("quantum dots", "soil", "Soil science");
        assertThat(r.rights()).as("chosen in the wizard").isNull();
        assertThat(r.volume()).isEqualTo("12");
        assertThat(r.issue()).isEqualTo("3");
        assertThat(r.pageStart()).isEqualTo("45");
        assertThat(r.pageEnd()).isEqualTo("67");
    }

    @Test
    void authorsInRankOrderWithEveryKindOfAgent() {
        PublicationRecord r = reader.read(NS + "n100").record();
        assertThat(r.contributors()).containsExactly(
                new Contributor("Depositor", "Jane Q.", null),
                new Contributor("李", "伟", "0000-0002-1825-0097"),
                new Contributor("Øvergård", "Åse", null),
                new Contributor("SHAREOK Consortium", null, null),
                new Contributor("Smith", "John", "0000-0001-5109-370X"));
    }

    @Test
    void authorsCarryTheirEmailsAndOrcidForTheAuthorshipCheck() {
        assertThat(reader.read(NS + "n100").authors()).containsExactly(
                new org.shareok.deposit.vivo.VivoPublication.Author(NS + "p2", null,
                        java.util.Set.of("vivo-depositor@test.invalid", "jane@test.invalid")), // "mailto:" dropped
                new org.shareok.deposit.vivo.VivoPublication.Author(NS + "p1", "0000-0002-1825-0097",
                        java.util.Set.of("li@test.invalid")),                                   // lower-cased
                new org.shareok.deposit.vivo.VivoPublication.Author(NS + "p3", "0000-0001-5109-370X", java.util.Set.of()));
        assertThat(reader.read(NS + "n101").authors()).isEmpty();
    }

    @Test
    void personUrisAreKeptForTheAuthorshipCheck() {
        assertThat(reader.read(NS + "n100").authorPersonUris())
                .containsExactly(NS + "p2", NS + "p1", NS + "p3")
                .doesNotContain(NS + "p4", NS + "v1", NS + "o1");
    }

    @Test
    void sparseReportUsesYearPrecisionAndEissn() {
        PublicationRecord r = reader.read(NS + "n101").record();
        assertThat(r.issued()).isEqualTo("2019");
        assertThat(r.issn()).isEqualTo("8765-4321");
        assertThat(r.contributors()).isEmpty();
        assertThat(r.doi()).isNull();
        assertThat(r.type()).isEqualTo("http://purl.org/ontology/bibo/Report");
    }

    @Test
    void theRecordCrosswalksToDSpaceMetadata() {
        TargetMetadata md = YamlCrosswalk.load("dspace-dc").map(reader.read(NS + "n100").record());
        assertThat(md.values("creator")).containsExactly("Depositor, Jane Q.", "李, 伟", "Øvergård, Åse",
                "SHAREOK Consortium", "Smith, John");
        assertThat(md.first("identifier")).isEqualTo("https://doi.org/10.1234/QD.2026.7");
        assertThat(md.first("type")).isEqualTo("Article");
        assertThat(md.first("issued")).isEqualTo("2026-03");
    }

    @Test
    void refusesNonPublicationsAndUnknownUris() {
        assertThatThrownBy(() -> reader.read(NS + "p1")).isInstanceOf(PublicationNotFoundException.class)
                .hasMessageContaining("not a publication");
        assertThatThrownBy(() -> reader.read(NS + "n999")).isInstanceOf(PublicationNotFoundException.class)
                .hasMessageContaining("no record");
    }

    @Test
    void neverQueriesAUriOutsideTheNamespace() {
        assertThatThrownBy(() -> reader.read("https://evil.example.org/individual/n100"))
                .isInstanceOf(VivoIri.InvalidPublicationUriException.class);
        assertThatThrownBy(() -> reader.read(NS + "n100> } ; DROP ALL ; #"))
                .isInstanceOf(VivoIri.InvalidPublicationUriException.class);
        assertThat(sparql.queries).isEmpty();
    }

    @Test
    void everyQueryBindsThePublicationThroughValues() {
        reader.read(NS + "n100");
        assertThat(sparql.queries).hasSize(4)
                .allSatisfy(q -> assertThat(q).contains("VALUES ?pub { <" + NS + "n100> }").doesNotContain("$PUB$"));
    }

    @Test
    void datePrecision() {
        String v = "http://vivoweb.org/ontology/core#";
        assertThat(VivoPublicationReader.date("2026-03-15T10:00:00", v + "yearPrecision")).isEqualTo("2026");
        assertThat(VivoPublicationReader.date("2026-03-15T10:00:00", v + "yearMonthDayPrecision")).isEqualTo("2026-03-15");
        assertThat(VivoPublicationReader.date("2026-03-15T10:00:00", v + "yearMonthDayTimePrecision")).isEqualTo("2026-03-15");
        assertThat(VivoPublicationReader.date("2026-03-15T10:00:00", null)).isEqualTo("2026-03-15");
        assertThat(VivoPublicationReader.date(null, null)).isNull();
    }
}
