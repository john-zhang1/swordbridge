package org.shareok.deposit.vivo;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shareok.deposit.credentials.Credentials;
import org.shareok.deposit.target.ErrorClass;

@WireMockTest
class VivoSparqlClientTest {

    static final String PASSWORD = "vivo-p@ss&word=1";
    VivoSparqlClient client;

    @BeforeEach
    void setUp(WireMockRuntimeInfo wm) {
        VivoProperties p = new VivoProperties(URI.create(wm.getHttpBaseUrl() + "/vivo"), "https://x/individual/",
                "file:x", Duration.ofSeconds(2));
        client = new VivoSparqlClient(p, ref -> new Credentials("api@vivo.example.edu", PASSWORD),
                HttpClient.newHttpClient(), new ObjectMapper());
    }

    @Test
    void postsCredentialsAndQueryAsFormFields() {
        stubFor(post("/vivo/api/sparqlQuery").willReturn(okJson("""
                {"head":{"vars":["t","n"]},"results":{"bindings":[
                  {"t":{"type":"literal","xml:lang":"en","value":"Title"},
                   "n":{"type":"literal","datatype":"http://www.w3.org/2001/XMLSchema#int","value":"2"}},
                  {"t":{"type":"uri","value":"https://x/individual/n1"}}]}}""")));

        var rows = client.select("SELECT * WHERE { ?s ?p ?o }");

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("t")).isEqualTo(RdfTerm.literal("Title", "en", null));
        assertThat(rows.get(0).get("n").datatype()).endsWith("#int");
        assertThat(rows.get(1).get("t")).isEqualTo(RdfTerm.uri("https://x/individual/n1"));
        assertThat(rows.get(1)).doesNotContainKey("n");
        verify(postRequestedFor(urlEqualTo("/vivo/api/sparqlQuery"))
                .withHeader("Accept", equalTo("application/sparql-results+json"))
                .withHeader("Content-Type", containing("application/x-www-form-urlencoded"))
                .withRequestBody(containing("email=api%40vivo.example.edu"))
                .withRequestBody(containing("password=" + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8)))
                .withRequestBody(containing("query=SELECT+*+WHERE")));
        verify(0, getRequestedFor(anyUrl()));
    }

    private ErrorClass classOf(int status) {
        stubFor(post("/vivo/api/sparqlQuery").willReturn(aResponse().withStatus(status).withBody("nope")));
        try {
            client.select("SELECT * {}");
        } catch (VivoReadException e) {
            assertThat(e.getMessage()).doesNotContain(PASSWORD);
            return e.errorClass();
        }
        throw new AssertionError();
    }

    @Test
    void classifiesFailures() {
        assertThat(classOf(401)).as("bad login or no USE_SPARQL_QUERY_API").isEqualTo(ErrorClass.CONFIGURATION);
        assertThat(classOf(406)).isEqualTo(ErrorClass.CONFIGURATION);
        assertThat(classOf(400)).as("our query is wrong").isEqualTo(ErrorClass.PERMANENT);
        assertThat(classOf(500)).isEqualTo(ErrorClass.RETRYABLE);
        assertThat(classOf(503)).isEqualTo(ErrorClass.RETRYABLE);
    }

    @Test
    void timeoutIsRetryable() {
        stubFor(post("/vivo/api/sparqlQuery").willReturn(okJson("{}").withFixedDelay(3000)));
        assertThatThrownBy(() -> client.select("SELECT * {}")).isInstanceOf(VivoReadException.class)
                .extracting(e -> ((VivoReadException) e).errorClass()).isEqualTo(ErrorClass.RETRYABLE);
    }

    @Test
    void queryEndpointPath() {
        assertThat(new VivoProperties(URI.create("https://v.example.edu/"), null, null, null).queryEndpoint())
                .hasToString("https://v.example.edu/api/sparqlQuery");
        assertThat(new VivoProperties(URI.create("https://v.example.edu/vivo"), null, null, null).queryEndpoint())
                .hasToString("https://v.example.edu/vivo/api/sparqlQuery");
    }
}
