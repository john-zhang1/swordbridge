package org.shareok.deposit.target;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shareok.deposit.credentials.Credentials;
import org.shareok.deposit.target.dspace.DSpaceSwordV2Target;

@WireMockTest
class RecoveryAndDoiLookupTest {

    static final String OBO = "jane@test.invalid";
    String base;
    DSpaceSwordV2Target target;

    @BeforeEach
    void setUp(WireMockRuntimeInfo wm) {
        base = wm.getHttpBaseUrl();
        target = new DSpaceSwordV2Target(new TargetProfile("test-target", "dspace-swordv2", URI.create(base + "/sd"), "file:x",
                true, null, 10, Map.of("default", URI.create(base + "/col/1")), "dspace-dc", Duration.ofSeconds(2),
                URI.create(base + "/server/api/"), "https://hdl.handle.net/", null, null, null, false),
                ref -> new Credentials("svc@x", "pw-secret"), HttpClient.newHttpClient(), Clock.systemUTC());
    }

    // ---------------------------------------------------------------- DOI lookup

    private static String hit(String handle, String name, String field, String... dois) {
        StringBuilder vals = new StringBuilder();
        for (String d : dois) {
            vals.append(vals.length() == 0 ? "" : ",").append("{\"value\":\"").append(d).append("\"}");
        }
        return """
                {"_embedded":{"indexableObject":{"uuid":"u-%1$s","handle":"%1$s","name":"%2$s",
                  "metadata":{"%3$s":[%4$s]}}}}""".formatted(handle, name, field, vals);
    }

    private void searchReturns(int total, String... hits) {
        stubFor(get(urlPathEqualTo("/server/api/discover/search/objects")).willReturn(okJson("""
                {"_embedded":{"searchResult":{"page":{"totalElements":%d},
                  "_embedded":{"objects":[%s]}}}}""".formatted(total, String.join(",", hits)))));
    }

    @Test
    void exactDoiMatchesInAnyStoredFormAndLongerDoisAreIgnored() {
        searchReturns(4,
                hit("11244/1", "Exact bare", "dc.identifier.doi", "10.1080/2331.2018.14"),
                hit("11244/2", "URL form, other case", "dc.identifier.doi", "https://doi.org/10.1080/2331.2018.14".toUpperCase()
                        .replace("HTTPS://DOI.ORG", "https://doi.org")),
                hit("11244/3", "Longer DOI (tokeniser false positive)", "dc.identifier.doi", "10.1080/2331.2018.14.v2"),
                hit("11244/4", "Plain identifier field", "dc.identifier", "doi:10.1080/2331.2018.14"));

        var found = target.findByDoi("https://dx.doi.org/10.1080/2331.2018.14");

        assertThat(found).extracting(DoiLookup.ExistingItem::identifier).containsExactly("11244/1", "11244/2", "11244/4");
        assertThat(found.get(0).url()).isEqualTo("https://hdl.handle.net/11244/1");
        verify(getRequestedFor(urlPathEqualTo("/server/api/discover/search/objects"))
                .withQueryParam("dsoType", equalTo("ITEM"))
                .withQueryParam("query", equalTo(
                        "dc.identifier.doi:\"10.1080/2331.2018.14\" OR dc.identifier:\"10.1080/2331.2018.14\""))
                .withoutHeader("Authorization"));
    }

    @Test
    void everyPageOfCandidatesIsCompared() {
        String path = "/server/api/discover/search/objects";
        stubFor(get(urlPathEqualTo(path)).withQueryParam("page", equalTo("0")).willReturn(okJson("""
                {"_embedded":{"searchResult":{"page":{"totalElements":150},"_embedded":{"objects":[%s]}}}}"""
                .formatted(hit("11244/1", "Longer DOI", "dc.identifier.doi", "10.1/x.v2")))));
        stubFor(get(urlPathEqualTo(path)).withQueryParam("page", equalTo("1")).willReturn(okJson("""
                {"_embedded":{"searchResult":{"page":{"totalElements":150},"_embedded":{"objects":[%s]}}}}"""
                .formatted(hit("11244/9", "The match, on the second page", "dc.identifier.doi", "10.1/x")))));

        assertThat(target.findByDoi("10.1/x")).extracting(DoiLookup.ExistingItem::identifier).containsExactly("11244/9");
        verify(2, getRequestedFor(urlPathEqualTo(path)));
    }

    @Test
    void moreCandidatesThanCanBeComparedIsAnErrorNotAnAllClear() {
        searchReturns(2001);
        assertThatThrownBy(() -> target.findByDoi("10.1/x")).isInstanceOf(DepositTargetException.class)
                .extracting(e -> ((DepositTargetException) e).errorClass()).isEqualTo(ErrorClass.PERMANENT);
    }

    @Test
    void noMatchAndNonDois() {
        searchReturns(0);
        assertThat(target.findByDoi("10.9999/none")).isEmpty();
        assertThat(target.findByDoi("not a doi")).isEmpty();
        verify(1, getRequestedFor(anyUrl()));
    }

    @Test
    void lookupFailuresAreClassified() {
        stubFor(get(urlPathEqualTo("/server/api/discover/search/objects")).willReturn(aResponse().withStatus(503)));
        assertThatThrownBy(() -> target.findByDoi("10.1/x")).isInstanceOf(DepositTargetException.class)
                .extracting(e -> ((DepositTargetException) e).errorClass()).isEqualTo(ErrorClass.RETRYABLE);
        stubFor(get(urlPathEqualTo("/server/api/discover/search/objects")).willReturn(aResponse().withStatus(404)));
        assertThatThrownBy(() -> target.findByDoi("10.1/x")).isInstanceOf(DepositTargetException.class)
                .extracting(e -> ((DepositTargetException) e).errorClass()).isEqualTo(ErrorClass.CONFIGURATION);
    }

    // ---------------------------------------------------------------- deposit recovery

    private String receipt(String id, String source) {
        return """
                <entry xmlns="http://www.w3.org/2005/Atom" xmlns:dcterms="http://purl.org/dc/terms/">
                  <link rel="edit" href="%1$s/edit/%2$s"/>
                  <link rel="edit-media" href="%1$s/em/%2$s"/>
                  <link rel="http://purl.org/net/sword/terms/statement" type="application/rdf+xml" href="%1$s/st/%2$s.rdf"/>
                  <dcterms:source>%3$s</dcterms:source>
                </entry>""".formatted(base, id, source);
    }

    @Test
    void findsTheDepositorsItemsWhoseSourceMatches() {
        stubFor(get("/col/1").willReturn(aResponse().withStatus(200).withBody("""
                <feed xmlns="http://www.w3.org/2005/Atom">
                  <entry><id>%1$s/edit/a</id><title>Same title, other work</title></entry>
                  <entry><id>%1$s/edit/b</id><title>Slightly different title</title></entry>
                  <entry><id>%1$s/edit/gone</id><title>x</title></entry>
                </feed>""".formatted(base))));
        stubFor(get("/edit/a").willReturn(aResponse().withStatus(200).withBody(receipt("a", "https://vivo/ind/other"))));
        stubFor(get("/edit/b").willReturn(aResponse().withStatus(200).withBody(receipt("b", "https://vivo/ind/n1"))));
        stubFor(get("/edit/gone").willReturn(aResponse().withStatus(404)));

        var found = target.findDeposits(URI.create(base + "/col/1"), "https://vivo/ind/n1", OBO);

        assertThat(found).containsExactly(new DepositHandle(URI.create(base + "/edit/b"), URI.create(base + "/em/b"),
                URI.create(base + "/st/b.rdf")));
        verify(getRequestedFor(urlEqualTo("/col/1")).withHeader("On-Behalf-Of", equalTo(OBO)));
    }

    @Test
    void recoveryFailsLoudlyWhenTheListingFails() {
        stubFor(get("/col/1").willReturn(aResponse().withStatus(500)));
        assertThatThrownBy(() -> target.findDeposits(URI.create(base + "/col/1"), "s", OBO))
                .isInstanceOf(DepositTargetException.class);
    }
}
