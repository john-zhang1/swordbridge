package org.shareok.deposit.web;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shareok.deposit.auth.DSpaceAccount;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * Two repositories people can sign in to: the sign-in page offers both, the password goes to the
 * one chosen, and the wizard then names and deposits to that repository. Each repository's DSpace
 * REST API is WireMock (/one/api, /two/api).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("it")
class RepositoryPickerIT {

    static final WireMockServer DSPACE = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    @DynamicPropertySource
    static void targets(DynamicPropertyRegistry r) throws Exception {
        DSPACE.start();
        Path dir = Files.createTempDirectory("picker-targets");
        for (String[] t : new String[][] {{"one", "Repository One"}, {"two", "Repository Two"}}) {
            Files.writeString(dir.resolve(t[0] + ".yaml"), """
                    id: %1$s
                    adapter: dspace-swordv2
                    serviceDocument: %3$s/%1$s/swordv2/servicedocument
                    credentialRef: file:/nonexistent
                    onBehalfOf: true
                    maxFileSizeMb: 1
                    collections:
                      default: %3$s/%1$s/swordv2/collection/1/1
                    crosswalk: dspace-dc
                    restApi: %3$s/%1$s/api
                    name: %2$s
                    """.formatted(t[0], t[1], DSPACE.baseUrl()));
        }
        r.add("deposit.targets.location", () -> "file:" + dir + "/*.yaml");
        r.add("deposit.wizard.target", () -> "one");
        r.add("deposit.vivo.namespace", () -> "https://vivo.example.edu/individual/");
    }

    @AfterAll
    static void stop() {
        DSPACE.stop();
    }

    @Autowired MockMvc mvc;

    @BeforeEach
    void dspace() {
        DSPACE.resetAll();
        for (String t : new String[] {"one", "two"}) {
            DSPACE.stubFor(get("/" + t + "/api/security/csrf").willReturn(aResponse().withStatus(204)
                    .withHeader("DSPACE-XSRF-TOKEN", "tok")));
            DSPACE.stubFor(post("/" + t + "/api/authn/logout").willReturn(aResponse().withStatus(204)));
            DSPACE.stubFor(post("/" + t + "/api/authn/login").willReturn(aResponse().withStatus(401)));
        }
        DSPACE.stubFor(post("/two/api/authn/login").withRequestBody(equalTo("user=jane%40two.edu&password=pw"))
                .willReturn(aResponse().withStatus(200).withHeader("Authorization", "Bearer two-token")));
        DSPACE.stubFor(get(urlPathEqualTo("/two/api/authn/status")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("""
                        {"authenticated": true, "_embedded": {"eperson": {
                          "uuid": "11111111-2222-3333-4444-555555555555", "email": "jane@two.edu",
                          "metadata": {"eperson.firstname": [{"value": "Jane"}], "eperson.lastname": [{"value": "Two"}]}}}}""")));
    }

    Document page(String path, MockHttpSession session) throws Exception {
        return Jsoup.parse(mvc.perform(MockMvcRequestBuilders.get(path).session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    @Test
    void theSignInPageOffersEveryRepositoryAndTheDefaultIsChosen() throws Exception {
        Document login = page("/deposit/login", new MockHttpSession());
        assertThat(login.select("fieldset legend").text()).isEqualTo("Repository");
        assertThat(login.select("input[name=repository][type=radio]").eachAttr("value")).containsExactly("one", "two");
        assertThat(login.select("input[name=repository][checked]").val()).isEqualTo("one");
        assertThat(login.select("label[for=repository-1]").text()).isEqualTo("Repository Two");
        WizardIT.structure(login);
        assertThat(page("/deposit/login?repository=two", new MockHttpSession())
                .select("input[name=repository][checked]").val()).as("a link can preselect one").isEqualTo("two");
    }

    @Test
    void thePasswordGoesToTheChosenRepositoryAndTheWizardUsesIt() throws Exception {
        MockHttpSession session = new MockHttpSession();
        mvc.perform(MockMvcRequestBuilders.post("/deposit/login").param("repository", "two")
                        .param("email", "jane@two.edu").param("password", "pw").session(session).with(csrf()))
                .andExpect(status().is3xxRedirection());

        DSPACE.verify(1, postRequestedFor(urlEqualTo("/two/api/authn/login")));
        DSPACE.verify(0, postRequestedFor(urlEqualTo("/one/api/authn/login")));
        SecurityContext ctx = (SecurityContext) session.getAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        assertThat(((DSpaceAccount) ctx.getAuthentication().getPrincipal()).targetId()).isEqualTo("two");

        Document help = page("/deposit/help", session);
        assertThat(help.title()).isEqualTo("Help and contact – Deposit to Repository Two");
        assertThat(help.select(".site-header__name").text()).isEqualTo("Deposit to Repository Two");
        assertThat(help.select(".site-header__account").text()).contains("Jane Two");
    }

    @Test
    void aFailedAttemptKeepsTheChoiceAndNamesThatRepository() throws Exception {
        MockHttpSession session = new MockHttpSession();
        mvc.perform(MockMvcRequestBuilders.post("/deposit/login").param("repository", "two")
                .param("email", "jane@two.edu").param("password", "wrong").session(session).with(csrf()));
        Document again = page("/deposit/login", session);
        assertThat(again.select("input[name=repository][checked]").val()).isEqualTo("two");
        assertThat(again.select(".error-summary").text()).contains("signing in to Repository Two");
    }

    @Test
    void anUnknownRepositoryIsRefusedWithoutAskingAnyone() throws Exception {
        MockHttpSession session = new MockHttpSession();
        mvc.perform(MockMvcRequestBuilders.post("/deposit/login").param("repository", "elsewhere")
                .param("email", "jane@two.edu").param("password", "pw").session(session).with(csrf()));
        DSPACE.verify(0, postRequestedFor(urlPathEqualTo("/one/api/authn/login")));
        DSPACE.verify(0, postRequestedFor(urlPathEqualTo("/two/api/authn/login")));
        assertThat(page("/deposit/login", session).select(".error-summary").text()).contains("could not check");
    }
}
