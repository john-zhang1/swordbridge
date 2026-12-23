package org.shareok.deposit.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Component;

/**
 * Checks an email and password against a DSpace 9.2 REST API, the way the DSpace UI and ScholarDrop
 * do, and reads who the person is. The DSpace token is used for that one read and then logged out:
 * deposits go through the service account On-Behalf-Of the person, so nothing of the login is kept.
 *
 * <ol>
 *   <li>{@code GET /security/csrf}: the {@code DSPACE-XSRF-TOKEN} header and its cookie</li>
 *   <li>{@code POST /authn/login} ({@code user}, {@code password}): 200 + {@code Authorization: Bearer},
 *       401 for a wrong email or password (whichever authentication method, LDAP included)</li>
 *   <li>{@code GET /authn/status?embed=eperson}: uuid, email, netid, name</li>
 *   <li>{@code POST /authn/logout}: always, best effort</li>
 * </ol>
 * One HTTP client (and cookie jar) per login, so two people's cookies never mix.
 */
@Component
public class DSpaceLoginClient {

    private static final Logger log = LoggerFactory.getLogger(DSpaceLoginClient.class);
    private static final String CSRF_HEADER = "DSPACE-XSRF-TOKEN";

    private final ObjectMapper json;

    public DSpaceLoginClient(ObjectMapper json) {
        this.json = json;
    }

    /**
     * @throws BadCredentialsException        DSpace refused the email or password
     * @throws AuthenticationServiceException DSpace could not be asked (down, timeout, unexpected answer)
     */
    public DSpaceAccount login(String targetId, URI restApi, Duration timeout, String email, String password) {
        String base = restApi.toString().replaceAll("/+$", "");
        long t0 = System.nanoTime();
        try (HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10)).version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).build()) {
            HttpResponse<byte[]> csrf = send(http, request(base + "/security/csrf", timeout).GET(), "csrf");
            String token = csrf.headers().firstValue(CSRF_HEADER)
                    .orElseThrow(() -> new AuthenticationServiceException("DSpace sent no CSRF token"));

            String form = "user=" + enc(email) + "&password=" + enc(password);
            HttpResponse<byte[]> login = send(http, request(base + "/authn/login", timeout)
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    .header("X-XSRF-TOKEN", token)
                    .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8)), "login");
            token = login.headers().firstValue(CSRF_HEADER).orElse(token);
            int status = login.statusCode();
            log.info("dspace login target={} user=\"{}\" -> {} ({} ms)", targetId, email, status,
                    (System.nanoTime() - t0) / 1_000_000);
            if (status == 401) {
                throw new BadCredentialsException("DSpace refused the email or password");
            }
            Optional<String> bearer = login.headers().firstValue("Authorization");
            if (status != 200 || bearer.isEmpty()) {
                throw new AuthenticationServiceException("DSpace login answered HTTP " + status);
            }
            try {
                HttpResponse<byte[]> st = send(http, request(base + "/authn/status?embed=eperson", timeout)
                        .header("Authorization", bearer.get()).GET(), "status");
                if (st.statusCode() != 200) {
                    throw new AuthenticationServiceException("DSpace login status answered HTTP " + st.statusCode());
                }
                return account(targetId, st.body());
            } finally {
                logout(http, base, timeout, bearer.get(), token);
            }
        }
    }

    DSpaceAccount account(String targetId, byte[] body) {
        JsonNode st;
        try {
            st = json.readTree(body);
        } catch (IOException e) {
            throw new AuthenticationServiceException("DSpace login status is not JSON");
        }
        JsonNode ep = st.path("_embedded").path("eperson");
        if (!st.path("authenticated").asBoolean(false) || !ep.isObject()) {
            throw new AuthenticationServiceException("DSpace did not confirm the login");
        }
        String email = text(ep.path("email"));
        String uuid = text(ep.path("uuid"));
        if (uuid == null) {
            uuid = text(ep.path("id"));
        }
        if (email == null || uuid == null) {
            throw new AuthenticationServiceException("DSpace's account has no email or id");
        }
        String first = firstValue(ep, "eperson.firstname");
        String last = firstValue(ep, "eperson.lastname");
        String name = ((first == null ? "" : first) + " " + (last == null ? "" : last)).strip();
        return new DSpaceAccount(targetId, UUID.fromString(uuid), email, text(ep.path("netid")),
                name.isEmpty() ? email : name, firstValue(ep, "eperson.orcid"));
    }

    private void logout(HttpClient http, String base, Duration timeout, String bearer, String token) {
        try {
            HttpResponse<byte[]> r = send(http, request(base + "/authn/logout", timeout)
                    .header("Authorization", bearer).header("X-XSRF-TOKEN", token)
                    .POST(HttpRequest.BodyPublishers.noBody()), "logout");
            if (r.statusCode() != 204 && r.statusCode() != 200) {
                log.warn("dspace logout after login check answered HTTP {}", r.statusCode());
            }
        } catch (AuthenticationServiceException e) {
            log.warn("dspace logout after login check failed: {}", e.getMessage());
        }
    }

    private static HttpRequest.Builder request(String uri, Duration timeout) {
        return HttpRequest.newBuilder(URI.create(uri)).timeout(timeout).header("Accept", "application/json")
                .header("User-Agent", "swordbridge/0.1");
    }

    private static HttpResponse<byte[]> send(HttpClient http, HttpRequest.Builder b, String step) {
        try {
            return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new AuthenticationServiceException("DSpace " + step + " failed: " + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AuthenticationServiceException("DSpace " + step + " interrupted");
        }
    }

    private static String firstValue(JsonNode eperson, String field) {
        JsonNode v = eperson.path("metadata").path(field);
        return v.isArray() && !v.isEmpty() ? text(v.get(0).path("value")) : null;
    }

    private static String text(JsonNode n) {
        return n.isTextual() && !n.asText().isBlank() ? n.asText() : null;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
