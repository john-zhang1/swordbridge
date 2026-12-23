package org.shareok.deposit.target.swordv2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.shareok.deposit.target.DepositHandle;
import org.shareok.deposit.target.DepositTargetException;
import org.shareok.deposit.target.ServiceDescription;

/** Parsers against real DSpace 9.2 responses. */
class SwordV2ParsingTest {

    static byte[] fixture(String name) {
        try (InputStream in = SwordV2ParsingTest.class.getResourceAsStream("/fixtures/" + name)) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void serviceDocument() {
        ServiceDescription sd = SwordV2Target.parseServiceDocument(fixture("servicedocument.xml"));
        URI col = URI.create("http://localhost:8080/server/swordv2/collection/123456789/343072");
        var info = sd.collection(col).orElseThrow();
        assertThat(info.title()).isEqualTo("VIVO Deposit Spike");
        assertThat(info.mediation()).isTrue();
        assertThat(info.acceptPackaging()).contains("http://purl.org/net/sword/package/Binary");
    }

    @Test
    void receiptPicksTheRealEmIriAndTheOreStatement() {
        DepositHandle h = SwordV2Target.parseReceipt(fixture("receipt.xml"));
        String base = "http://localhost:8080/server/swordv2/";
        String id = "4113481d-e3c4-40ae-9544-65ceba95a543";
        assertThat(h.editIri()).isEqualTo(URI.create(base + "edit/" + id));
        // DSpace also lists edit-media/<id>.atom (a feed); that is not the EM-IRI.
        assertThat(h.editMediaIri()).isEqualTo(URI.create(base + "edit-media/" + id));
        assertThat(h.statementIri()).isEqualTo(URI.create(base + "statement/" + id + ".rdf"));
    }

    @Test
    void receiptWithoutIrisIsAmbiguous() {
        byte[] xml = "<entry xmlns=\"http://www.w3.org/2005/Atom\"/>".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> SwordV2Target.parseReceipt(xml)).isInstanceOf(DepositTargetException.class);
    }

    @Test
    void oreStatement() {
        var s = SwordV2Target.parseOreStatement(fixture("statement.rdf"));
        assertThat(s.stateUri()).isEqualTo("http://dspace.org/state/inreview");
        assertThat(s.fileNames()).containsExactly("spike-article.pdf");
    }

    @Test
    void oreStatementDecodesFileNames() {
        String rdf = """
                <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                         xmlns:ore="http://www.openarchives.org/ore/terms/">
                  <ore:Aggregation><ore:aggregates>
                    <ore:AggregatedResource rdf:about="http://x/edit-media/bitstream/1/r%C3%A9sum%C3%A9%20a+b.pdf"/>
                  </ore:aggregates></ore:Aggregation></rdf:RDF>""";
        var s = SwordV2Target.parseOreStatement(rdf.getBytes(StandardCharsets.UTF_8));
        assertThat(s.fileNames()).containsExactly("résumé a+b.pdf");
        assertThat(s.stateUri()).isNull();
    }

    @Test
    void swordErrorSummary() {
        String err = """
                <sword:error xmlns:sword="http://purl.org/net/sword/terms/" xmlns="http://www.w3.org/2005/Atom"
                    href="http://purl.org/net/sword/error/ErrorChecksumMismatch">
                  <summary>Checksum   mismatch</summary><sword:verboseDescription>md5 differs</sword:verboseDescription>
                </sword:error>""";
        assertThat(SwordV2Target.swordErrorSummary(err.getBytes(StandardCharsets.UTF_8)))
                .isEqualTo("http://purl.org/net/sword/error/ErrorChecksumMismatch: Checksum mismatch (md5 differs)");
        assertThat(SwordV2Target.swordErrorSummary("{\"status\":500}".getBytes(StandardCharsets.UTF_8))).isEmpty();
    }

    @Test
    void contentDispositionHasAsciiFallbackAndUtf8Name() {
        assertThat(SwordV2Target.rfc6266ContentDisposition("paper.pdf")).isEqualTo("attachment; filename=\"paper.pdf\"");
        assertThat(SwordV2Target.rfc6266ContentDisposition("résumé \"v2\".pdf"))
                .isEqualTo("attachment; filename=\"r_sum_ _v2_.pdf\"; filename*=UTF-8''r%C3%A9sum%C3%A9%20%22v2%22.pdf");
    }
}
