package org.shareok.deposit.vivo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** The write-back's real SPARQL Update, executed by Jena against the VIVO-shaped fixture. */
class VivoLinkWriterTest {

    static final String NS = "https://vivo.example.edu/individual/";
    static final String URL = "https://hdl.handle.net/11244/344001";
    static final String PREFIXES = """
            PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
            PREFIX vivo: <http://vivoweb.org/ontology/core#>
            PREFIX obo: <http://purl.obolibrary.org/obo/>
            PREFIX vcard: <http://www.w3.org/2006/vcard/ns#>
            """;

    JenaSparqlClient sparql;
    VivoLinkWriter writer;

    @BeforeEach
    void setUp() {
        sparql = new JenaSparqlClient("/fixtures/vivo-sample.ttl");
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("sparql", sparql);
        beans.addBean("props", new VivoProperties(URI.create("https://vivo.example.edu/"), NS, "file:x", null));
        writer = new VivoLinkWriter(beans.getBeanProvider(SparqlClient.class), beans.getBeanProvider(VivoProperties.class));
    }

    private List<Map<String, RdfTerm>> links(String local) {
        return sparql.select(PREFIXES + """
                SELECT ?vcard ?kind ?back ?link ?url ?label ?rank WHERE {
                  <%1$s%2$s> obo:ARG_2000028 ?vcard .
                  OPTIONAL { ?vcard a ?kind FILTER(?kind = vcard:Kind) }
                  OPTIONAL { ?vcard obo:ARG_2000029 ?back }
                  ?vcard vcard:hasURL ?link . ?link a vcard:URL ; vcard:url ?url .
                  OPTIONAL { ?link rdfs:label ?label } OPTIONAL { ?link vivo:rank ?rank }
                } ORDER BY ?rank""".formatted(NS, local));
    }

    @Test
    void writesVivosOwnWebPageStructure() {
        assertThat(writer.writeLink(NS + "n100", URL, "SHAREOK")).isEqualTo(VivoLinkWriter.Outcome.LINKED);
        var rows = links("n100");
        assertThat(rows).hasSize(1);
        var r = rows.get(0);
        assertThat(r.get("vcard").value()).isEqualTo(NS + "n100-shareok-vcard");
        assertThat(r.get("kind").value()).isEqualTo("http://www.w3.org/2006/vcard/ns#Kind");
        assertThat(r.get("back").value()).isEqualTo(NS + "n100");
        assertThat(r.get("link").value()).isEqualTo(NS + "n100-shareok-url-" + VivoLinkWriter.shortHash(URL));
        assertThat(r.get("url").value()).isEqualTo(URL);
        assertThat(r.get("url").datatype()).isEqualTo("http://www.w3.org/2001/XMLSchema#anyURI");
        assertThat(r.get("label").value()).isEqualTo("Full text in SHAREOK");
        assertThat(r.get("rank").value()).isEqualTo("1");
        assertThat(sparql.updates.get(0)).contains("GRAPH <http://vitro.mannlib.cornell.edu/default/vitro-kb-2>");
    }

    @Test
    void repeatingIsHarmless() {
        writer.writeLink(NS + "n100", URL, "SHAREOK");
        assertThat(writer.writeLink(NS + "n100", URL, "SHAREOK")).isEqualTo(VivoLinkWriter.Outcome.ALREADY_LINKED);
        assertThat(sparql.updates).hasSize(1);
        assertThat(links("n100")).hasSize(1);
    }

    @Test
    void reusesAnExistingVcardAndRanksAfterItsLinks() {
        sparql.update(PREFIXES + """
                INSERT DATA { GRAPH <http://vitro.mannlib.cornell.edu/default/vitro-kb-2> {
                  <%1$sn101> obo:ARG_2000028 <%1$sexisting-vcard> .
                  <%1$sexisting-vcard> a vcard:Kind ; vcard:hasURL <%1$sexisting-url> .
                  <%1$sexisting-url> a vcard:URL ; vcard:url "https://publisher.example/report" ; vivo:rank 3 .
                } }""".formatted(NS));
        assertThat(writer.writeLink(NS + "n101", URL, "SHAREOK")).isEqualTo(VivoLinkWriter.Outcome.LINKED);
        var rows = links("n101");
        assertThat(rows).extracting(r -> r.get("vcard").value()).containsOnly(NS + "existing-vcard");
        assertThat(rows).extracting(r -> r.get("url").value()).containsExactly("https://publisher.example/report", URL);
        assertThat(rows.get(1).get("rank").value()).isEqualTo("4");
    }

    @Test
    void aLinkSomeoneAlreadyAddedIsRespected() {
        sparql.update(PREFIXES + """
                INSERT DATA { GRAPH <http://vitro.mannlib.cornell.edu/default/vitro-kb-2> {
                  <%1$sn101> obo:ARG_2000028 <%1$sv2> . <%1$sv2> vcard:hasURL <%1$su2> .
                  <%1$su2> a vcard:URL ; vcard:url "%2$s" ; rdfs:label "SHAREOK copy" .
                } }""".formatted(NS, URL));
        assertThat(writer.writeLink(NS + "n101", URL, "SHAREOK")).isEqualTo(VivoLinkWriter.Outcome.ALREADY_LINKED);
    }

    @Test
    void refusesNonPublicationsAndUnsafeInput() {
        assertThat(writer.writeLink(NS + "p1", URL, "SHAREOK")).isEqualTo(VivoLinkWriter.Outcome.NOT_A_PUBLICATION);
        assertThat(writer.writeLink(NS + "n999", URL, "SHAREOK")).isEqualTo(VivoLinkWriter.Outcome.NOT_A_PUBLICATION);
        assertThatThrownBy(() -> writer.writeLink("https://evil.example/x", URL, "SHAREOK"))
                .isInstanceOf(VivoIri.InvalidPublicationUriException.class);
        assertThatThrownBy(() -> writer.writeLink(NS + "n100", "javascript:alert(1)", "SHAREOK")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> writer.writeLink(NS + "n100", "https://x/\" } ; DROP ALL ; #", "SHAREOK"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(sparql.updates).isEmpty();
    }

    @Test
    void aNewHandleForTheSamePublicationGetsItsOwnLink() {
        writer.writeLink(NS + "n100", URL, "SHAREOK");
        assertThat(writer.writeLink(NS + "n100", "https://hdl.handle.net/11244/344999", "SHAREOK")).isEqualTo(VivoLinkWriter.Outcome.LINKED);
        var rows = links("n100");
        assertThat(rows).extracting(r -> r.get("link").value()).doesNotHaveDuplicates().hasSize(2);
        assertThat(rows).extracting(r -> r.get("rank").value()).containsExactly("1", "2");
        assertThat(rows).extracting(r -> r.get("vcard").value()).containsOnly(NS + "n100-shareok-vcard");
    }

    @Test
    void literalsAreEscaped() {
        assertThat(VivoLinkWriter.literal("a\"b\\c\nd")).isEqualTo("\"a\\\"b\\\\c\\nd\"");
    }
}
