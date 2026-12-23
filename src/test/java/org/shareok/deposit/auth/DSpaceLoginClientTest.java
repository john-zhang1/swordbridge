package org.shareok.deposit.auth;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.BadCredentialsException;

/** The DSpace REST login handshake, as measured on DSpace 9.2 (2026-11-12). */
@WireMockTest
@ExtendWith(OutputCaptureExtension.class)
class DSpaceLoginClientTest {

    static final String PASSWORD = "Campus-LDAP-Passw0rd!";
    static final UUID EPERSON = UUID.fromString("6f0a4a5e-1d2c-4b8e-9f3a-2b7c1d0e9a11");

    DSpaceLoginClient client;
    URI api;

    @BeforeEach
    void setUp(WireMockRuntimeInfo wm) {
        client = new DSpaceLoginClient(new ObjectMapper());
        api = URI.create(wm.getHttpBaseUrl() + "/server/api/");
        stubFor(get("/server/api/security/csrf").willReturn(aResponse().withStatus(204)
                .withHeader("DSPACE-XSRF-TOKEN", "tok-1")
                .withHeader("Set-Cookie", "DSPACE-XSRF-COOKIE=tok-1; Path=/server; HttpOnly")));
        stubFor(post("/server/api/authn/logout").willReturn(aResponse().withStatus(204)));
    }

    static void loginAnswers(int status) {
        var r = aResponse().withStatus(status);
        if (status == 200) {
            r = r.withHeader("Authorization", "Bearer eyJ.jwt.sig").withHeader("DSPACE-XSRF-TOKEN", "tok-2");
        }
        stubFor(post("/server/api/authn/login").willReturn(r));
    }

    static void statusAnswers(String body) {
        stubFor(get(urlPathEqualTo("/server/api/authn/status")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(body)));
    }

    static String status(String metadata) {
        return """
                {"authenticated": true, "authenticationMethod": "ldap", "type": "status",
                 "_embedded": {"eperson": {"uuid": "%s", "id": "%s", "email": "jane@ou.edu", "netid": "jane0001",
                   "canLogIn": true, "type": "eperson", "metadata": {%s}}}}""".formatted(EPERSON, EPERSON, metadata);
    }

    @Test
    void signsInReadsTheAccountAndLogsTheTokenOut(CapturedOutput out) {
        loginAnswers(200);
        statusAnswers(status("""
                "eperson.firstname": [{"value": "Jane"}], "eperson.lastname": [{"value": "Depositor"}],
                "eperson.orcid": [{"value": "0000-0002-1825-0097"}]"""));

        DSpaceAccount a = client.login("shareok", api, Duration.ofSeconds(5), "jane@ou.edu", PASSWORD);

        assertThat(a).isEqualTo(new DSpaceAccount("shareok", EPERSON, "jane@ou.edu", "jane0001", "Jane Depositor",
                "0000-0002-1825-0097"));
        assertThat(a.actorId()).isEqualTo("dspace:shareok:" + EPERSON);
        verify(postRequestedFor(urlEqualTo("/server/api/authn/login"))
                .withHeader("X-XSRF-TOKEN", equalTo("tok-1"))
                .withHeader("Cookie", containing("DSPACE-XSRF-COOKIE=tok-1"))
                .withRequestBody(equalTo("user=jane%40ou.edu&password=Campus-LDAP-Passw0rd%21")));
        verify(getRequestedFor(urlEqualTo("/server/api/authn/status?embed=eperson"))
                .withHeader("Authorization", equalTo("Bearer eyJ.jwt.sig")));
        verify(postRequestedFor(urlEqualTo("/server/api/authn/logout"))
                .withHeader("Authorization", equalTo("Bearer eyJ.jwt.sig"))
                .withHeader("X-XSRF-TOKEN", equalTo("tok-2")));
        assertThat(out.getAll()).doesNotContain(PASSWORD).doesNotContain("eyJ.jwt.sig")
                .contains("dspace login target=shareok user=\"jane@ou.edu\" -> 200");
    }

    @Test
    void anAccountWithoutANameShowsItsEmail() {
        loginAnswers(200);
        statusAnswers(status(""));
        assertThat(client.login("t", api, Duration.ofSeconds(5), "jane@ou.edu", PASSWORD).displayName())
                .isEqualTo("jane@ou.edu");
    }

    @Test
    void aWrongPasswordIsBadCredentialsAndNothingElseIsAsked(CapturedOutput out) {
        loginAnswers(401);
        assertThatThrownBy(() -> client.login("t", api, Duration.ofSeconds(5), "jane@ou.edu", PASSWORD))
                .isInstanceOf(BadCredentialsException.class);
        verify(0, getRequestedFor(urlPathEqualTo("/server/api/authn/status")));
        verify(0, postRequestedFor(urlEqualTo("/server/api/authn/logout")));
        assertThat(out.getAll()).doesNotContain(PASSWORD);
    }

    @Test
    void dspaceTroubleIsAServiceProblemNotAWrongPassword() {
        loginAnswers(500);
        assertThatThrownBy(() -> client.login("t", api, Duration.ofSeconds(5), "jane@ou.edu", PASSWORD))
                .isInstanceOf(AuthenticationServiceException.class).hasMessageContaining("HTTP 500");
        loginAnswers(403); // CSRF refused
        assertThatThrownBy(() -> client.login("t", api, Duration.ofSeconds(5), "jane@ou.edu", PASSWORD))
                .isInstanceOf(AuthenticationServiceException.class);
        stubFor(post("/server/api/authn/login").willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        assertThatThrownBy(() -> client.login("t", api, Duration.ofSeconds(5), "jane@ou.edu", PASSWORD))
                .isInstanceOf(AuthenticationServiceException.class).hasMessageNotContaining(PASSWORD);
        stubFor(get("/server/api/security/csrf").willReturn(aResponse().withStatus(204)));
        assertThatThrownBy(() -> client.login("t", api, Duration.ofSeconds(5), "jane@ou.edu", PASSWORD))
                .isInstanceOf(AuthenticationServiceException.class).hasMessageContaining("CSRF");
    }

    @Test
    void theTokenIsLoggedOutEvenWhenTheStatusReadFails() {
        loginAnswers(200);
        statusAnswers("{\"authenticated\": false}");
        assertThatThrownBy(() -> client.login("t", api, Duration.ofSeconds(5), "jane@ou.edu", PASSWORD))
                .isInstanceOf(AuthenticationServiceException.class);
        verify(postRequestedFor(urlEqualTo("/server/api/authn/logout")));
    }

    @Test
    void eachLoginHasItsOwnCookieJar() {
        loginAnswers(200);
        statusAnswers(status(""));
        client.login("t", api, Duration.ofSeconds(5), "jane@ou.edu", PASSWORD);
        stubFor(get("/server/api/security/csrf").willReturn(aResponse().withStatus(204)
                .withHeader("DSPACE-XSRF-TOKEN", "tok-9")));
        client.login("t", api, Duration.ofSeconds(5), "bob@ou.edu", "other");
        verify(postRequestedFor(urlEqualTo("/server/api/authn/login"))
                .withRequestBody(containing("bob%40ou.edu")).withoutHeader("Cookie"));
    }
}
