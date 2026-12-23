package org.shareok.deposit.vivo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.shareok.deposit.credentials.CredentialException;
import org.shareok.deposit.credentials.CredentialProvider;
import org.shareok.deposit.credentials.Credentials;
import org.shareok.deposit.target.ErrorClass;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client for VIVO's SPARQL query API ({@code POST /api/sparqlQuery}, Vitro
 * {@code SparqlQueryApiController}). Measured against the VIVO/Vitro 1.16 source:
 * <ul>
 *   <li>Credentials are the {@code email} and {@code password} <b>form parameters</b>, not HTTP Basic.
 *       Always POST: a GET would put the password in the URL and in access logs.</li>
 *   <li>The account needs the {@code USE_SPARQL_QUERY_API} permission. Any login or permission
 *       failure is a 401, because an API call has no session.</li>
 *   <li>Results: {@code Accept: application/sparql-results+json}.</li>
 *   <li>Vitro logs a failed login's password at DEBUG ({@code VitroApiServlet}); keep that logger
 *       above DEBUG on the VIVO side.</li>
 * </ul>
 */
public class VivoSparqlClient implements SparqlClient {

    private static final Logger log = LoggerFactory.getLogger(VivoSparqlClient.class);
    static final String RESULTS_JSON = "application/sparql-results+json";

    private final VivoProperties props;
    private final CredentialProvider credentials;
    private final HttpClient http;
    private final ObjectMapper json;

    public VivoSparqlClient(VivoProperties props, CredentialProvider credentials, ObjectMapper json) {
        this(props, credentials, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NEVER).build(), json);
    }

    VivoSparqlClient(VivoProperties props, CredentialProvider credentials, HttpClient http, ObjectMapper json) {
        this.props = props;
        this.credentials = credentials;
        this.http = http;
        this.json = json;
    }

    @Override
    public List<Map<String, RdfTerm>> select(String query) {
        return parse(post(props.queryEndpoint(), props.credentialRef(), "query", query, RESULTS_JSON));
    }

    /**
     * {@code POST /api/sparqlUpdate} (Vitro SparqlUpdateApiController): same form-field login, needs
     * USE_SPARQL_UPDATE_API, and the update must name a GRAPH. Uses the write-back credential.
     */
    @Override
    public void update(String update) {
        post(props.updateEndpoint(), props.updateCredentialRef(), "update", update, "*/*");
    }

    private byte[] post(java.net.URI endpoint, String credentialRef, String field, String body, String accept) {
        Credentials c;
        try {
            c = credentials.resolve(credentialRef);
        } catch (CredentialException e) {
            throw new VivoReadException(ErrorClass.CONFIGURATION, 0, "VIVO credential: " + e.getMessage(), null);
        }
        String form = "email=" + enc(c.username()) + "&password=" + enc(c.password()) + "&" + field + "=" + enc(body);
        HttpRequest req = HttpRequest.newBuilder(endpoint)
                .timeout(props.requestTimeout())
                .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                .header("Accept", accept)
                .header("User-Agent", "swordbridge/0.1")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                .build();
        long t0 = System.nanoTime();
        HttpResponse<byte[]> r;
        try {
            r = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        } catch (HttpTimeoutException e) {
            throw new VivoReadException(ErrorClass.RETRYABLE, 0, "VIVO " + field + " timed out", e);
        } catch (IOException e) {
            throw new VivoReadException(ErrorClass.RETRYABLE, 0, "VIVO " + field + " failed: " + e.getClass().getSimpleName(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new VivoReadException(ErrorClass.RETRYABLE, 0, "VIVO " + field + " interrupted", e);
        }
        log.info("vivo POST {} -> {} ({} ms)", endpoint, r.statusCode(), (System.nanoTime() - t0) / 1_000_000);
        int s = r.statusCode();
        if (s == 200) {
            return r.body();
        }
        String text = new String(r.body(), StandardCharsets.UTF_8).replaceAll("\\s+", " ").strip();
        text = text.length() > 200 ? text.substring(0, 200) + "…" : text;
        ErrorClass ec = switch (s) {
            // Bad login, missing USE_SPARQL_QUERY_API, or a forced password change: all 401.
            case 401, 403, 406 -> ErrorClass.CONFIGURATION;
            case 408, 429, 500, 502, 503, 504 -> ErrorClass.RETRYABLE;
            default -> ErrorClass.PERMANENT; // 400: our query is wrong
        };
        throw new VivoReadException(ec, s, "VIVO " + field + ": HTTP " + s + (text.isEmpty() ? "" : " — " + text), null);
    }

    List<Map<String, RdfTerm>> parse(byte[] body) {
        try {
            JsonNode bindings = json.readTree(body).path("results").path("bindings");
            List<Map<String, RdfTerm>> rows = new ArrayList<>();
            for (JsonNode b : bindings) {
                Map<String, RdfTerm> row = new LinkedHashMap<>();
                for (Iterator<Map.Entry<String, JsonNode>> it = b.fields(); it.hasNext(); ) {
                    Map.Entry<String, JsonNode> e = it.next();
                    JsonNode v = e.getValue();
                    String type = v.path("type").asText();
                    RdfTerm.Kind kind = switch (type) {
                        case "uri" -> RdfTerm.Kind.URI;
                        case "bnode" -> RdfTerm.Kind.BNODE;
                        default -> RdfTerm.Kind.LITERAL; // "literal" and the legacy "typed-literal"
                    };
                    row.put(e.getKey(), new RdfTerm(kind, v.path("value").asText(),
                            v.hasNonNull("xml:lang") ? v.get("xml:lang").asText() : null,
                            v.hasNonNull("datatype") ? v.get("datatype").asText() : null));
                }
                rows.add(row);
            }
            return rows;
        } catch (IOException e) {
            throw new VivoReadException(ErrorClass.RETRYABLE, 200, "VIVO returned unparseable results", e);
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
