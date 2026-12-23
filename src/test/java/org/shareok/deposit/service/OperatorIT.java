package org.shareok.deposit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import javax.sql.DataSource;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shareok.deposit.domain.DepositState;
import org.shareok.deposit.domain.PublicationRecord;
import org.shareok.deposit.domain.PublicationRecord.Contributor;
import org.shareok.deposit.service.DepositService.DraftInput;
import org.shareok.deposit.service.FakeDepositTarget.Op;
import org.shareok.deposit.target.ErrorClass;
import org.shareok.deposit.target.TargetId;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Staff and operator tools: the staff page, its API, and that nobody else can use them. In the it
 * profile the dev user (it-user) is staff; "mallory" (a plain signed-in user) is not.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("it")
@TestPropertySource(properties = {"deposit.targets.location=classpath:it-targets/*.yaml",
        "deposit.vivo.namespace=https://vivo.example.edu/individual/",
        "deposit.operations.stuck-after=2h"})
class OperatorIT {

    @TestConfiguration
    static class Fake {
        @Bean
        FakeDepositTarget fakeTarget() {
            return new FakeDepositTarget();
        }

        @Bean
        org.shareok.deposit.vivo.JenaSparqlClient vivo() {
            return new org.shareok.deposit.vivo.JenaSparqlClient("/fixtures/vivo-sample.ttl");
        }
    }

    static final TargetId TARGET = new TargetId("fake-target");
    static final Actor JANE = new Actor("jane", "jane@test.invalid", false);
    static final Actor STAFF = new Actor("it-user", "vivo-depositor@test.invalid", true);

    @Autowired MockMvc mvc;
    @Autowired DepositService service;
    @Autowired OperatorService ops;
    @Autowired DepositRepository repo;
    @Autowired FakeDepositTarget fake;
    @Autowired DataSource dataSource;

    JdbcTemplate db;

    @BeforeEach
    void clean() {
        ItDatabaseGuard.wipe(dataSource);
        fake.reset();
        db = new JdbcTemplate(dataSource);
    }

    @AfterEach
    void resume() {
        repo.resumeTarget(TARGET, "it");
    }

    Deposit draft(String n) throws Exception {
        PublicationRecord r = new PublicationRecord("https://vivo.example.edu/individual/" + n, "Paper " + n,
                List.of(new Contributor("Depositor", "Jane", null)), null, "2026-03-15", null, null, null, null, null,
                "CC BY 4.0", null);
        Deposit d = service.create(new DraftInput(TARGET, r, true, false), JANE);
        service.addFile(d.id(), "paper.pdf",
                new ByteArrayInputStream(("%PDF-1.4 " + n).getBytes(StandardCharsets.US_ASCII)), JANE);
        return d;
    }

    static MockHttpServletRequestBuilder staff(MockHttpServletRequestBuilder b) {
        return b.with(httpBasic("it-user", "it-pass"));
    }

    Document page(MockHttpServletRequestBuilder b, int expected) throws Exception {
        MvcResult r = mvc.perform(b).andExpect(status().is(expected)).andReturn();
        return Jsoup.parse(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    MvcResult redirect(MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(staff(b).with(csrf())).andExpect(status().is3xxRedirection()).andReturn();
    }

    @Test
    void onlyStaffGetIn() throws Exception {
        Document d = page(get("/deposit/staff").with(user("mallory")), 403);
        assertThat(d.select("h1").text()).isEqualTo("Library staff only");
        assertThat(page(get("/deposit").with(user("mallory")), 200).select("nav a").eachText()).doesNotContain("Staff");
        assertThat(page(staff(get("/deposit")), 200).select("nav a").eachText()).contains("Staff");

        mvc.perform(get("/api/staff/overview").with(user("mallory"))).andExpect(status().isForbidden());
        mvc.perform(post("/api/targets/fake-target/pause").with(user("mallory")).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"x\"}")).andExpect(status().isForbidden());
        mvc.perform(post("/deposit/staff/targets/fake-target/pause").with(user("mallory")).with(csrf())
                .param("reason", "x")).andExpect(status().isForbidden());
        assertThat(repo.pauseReason(TARGET)).isEmpty();
        mvc.perform(post("/api/targets/fake-target/pause").with(httpBasic("it-user", "it-pass"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"x\"}"))
                .andExpect(status().isForbidden()); // no CSRF token
    }

    @Test
    void theOverviewShowsWhatNeedsAPerson() throws Exception {
        fake.failNext(Op.CREATE, ErrorClass.PERMANENT, false);
        Deposit failed = draft("p1");
        assertThat(service.submit(failed.id(), JANE).state()).isEqualTo(DepositState.FAILED_PERMANENT);
        fake.failNext(Op.CREATE, ErrorClass.RETRYABLE, false);
        Deposit retrying = draft("p2");
        assertThat(service.submit(retrying.id(), JANE).state()).isEqualTo(DepositState.FAILED_RETRYABLE);
        fake.failNext(Op.ADD_FILE, ErrorClass.RETRYABLE, false);
        Deposit stuck = draft("p3");
        service.submit(stuck.id(), JANE);
        // as if the service stopped mid-send three hours ago
        db.update("UPDATE deposit SET state = 'ENTRY_CREATED', updated_at = now() - interval '3 hours', "
                + "next_attempt_at = NULL WHERE id = ?", stuck.id());
        Deposit fresh = draft("p4");
        service.submit(fresh.id(), JANE);
        db.update("UPDATE deposit SET state = 'FILES_SENT' WHERE id = ?", fresh.id()); // recent: not stuck

        OperatorService.Overview o = ops.overview(STAFF);
        assertThat(o.failedPermanent()).extracting(Deposit::id).containsExactly(failed.id());
        assertThat(o.retrying()).extracting(Deposit::id).containsExactly(retrying.id());
        assertThat(o.stuck()).extracting(Deposit::id).containsExactly(stuck.id());
        OperatorService.TargetStatus t = o.targets().stream().filter(x -> x.id().equals(TARGET)).findFirst().orElseThrow();
        assertThat(t.paused()).isFalse();
        assertThat(t.counts()).containsEntry(DepositState.FAILED_PERMANENT, 1).containsEntry(DepositState.FILES_SENT, 1);

        Document d = page(staff(get("/deposit/staff")), 200);
        assertThat(d.select("h1").text()).isEqualTo("Staff");
        assertThat(d.select("h2").eachText()).contains("Failed: needs a person (1)",
                "Stuck part-way through sending (1)", "Waiting to retry (1)");
        assertThat(d.select("#failed-heading ~ .table-scroll td").text()).contains("Paper p1", "PERMANENT",
                "jane@test.invalid");
        assertThat(d.select("button").eachText()).contains("Try again: Paper p1", "Try again: Paper p2",
                "Pause deposits to SHAREOK");
        assertThat(d.select(".table-scroll[tabindex=0][role=region][aria-labelledby]")).isNotEmpty();
        assertThat(d.select("label[for=reason-fake-target]").text()).isEqualTo("Why pause deposits to SHAREOK?");

        mvc.perform(staff(get("/api/staff/overview"))).andExpect(status().isOk());

        // a stuck deposit continues from where it stopped; a recently changed one is left alone
        assertThat(d.select("button").eachText()).contains("Continue sending: Paper p3");
        MvcResult r = redirect(post("/deposit/staff/deposits/" + fresh.id() + "/continue"));
        assertThat(r.getFlashMap().get("statusMessage").toString()).startsWith("Not continued")
                .contains("may still be sending");
        assertThat(repo.get(fresh.id()).state()).isEqualTo(DepositState.FILES_SENT);
        r = redirect(post("/deposit/staff/deposits/" + stuck.id() + "/continue"));
        assertThat(r.getFlashMap().get("statusMessage").toString()).contains("sending finished");
        assertThat(repo.get(stuck.id()).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(repo.eventSummaries(stuck.id())).contains("continue sending: - -> - ok",
                "complete: FILES_SENT -> SUBMITTED ok");
        assertThatThrownBy(() -> ops.continueSending(stuck.id(), JANE)).isInstanceOf(NotStaffException.class);
    }

    @Test
    void pauseAndResumeAreAuditedAndRetriesWaitForTheResume() throws Exception {
        MvcResult r = redirect(post("/deposit/staff/targets/fake-target/pause").param("reason", " "));
        assertThat(r.getFlashMap().get("statusMessage").toString()).startsWith("Not paused");
        assertThat(repo.pauseReason(TARGET)).isEmpty();

        fake.failNext(Op.CREATE, ErrorClass.RETRYABLE, false);
        Deposit d = draft("q1");
        service.submit(d.id(), JANE);

        redirect(post("/deposit/staff/targets/fake-target/pause").param("reason", "rotating the password"));
        assertThat(repo.pauseReason(TARGET)).contains("paused by staff: rotating the password");
        Document page = page(staff(get("/deposit/staff")), 200);
        assertThat(page.select("#target-fake-target").text()).contains("Paused since",
                "Reason: paused by staff: rotating the password");
        assertThat(page.select("#target-fake-target button").text()).isEqualTo("Resume deposits to SHAREOK");

        assertThatThrownBy(() -> ops.retry(d.id(), STAFF)).isInstanceOf(TargetPausedException.class);
        r = redirect(post("/deposit/staff/deposits/" + d.id() + "/retry"));
        assertThat(r.getFlashMap().get("statusMessage").toString()).contains("paused");
        assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.FAILED_RETRYABLE);

        assertThat(db.queryForObject("SELECT next_attempt_at > now() FROM deposit WHERE id = ?", Boolean.class, d.id()))
                .as("backing off").isTrue();
        redirect(post("/deposit/staff/targets/fake-target/resume"));
        assertThat(repo.pauseReason(TARGET)).isEmpty();
        assertThat(db.queryForObject("SELECT next_attempt_at <= now() FROM deposit WHERE id = ?", Boolean.class, d.id()))
                .as("due at once after the resume").isTrue();

        assertThat(ops.targetHistory(TARGET, STAFF)).extracting(DepositRepository.Event::action,
                DepositRepository.Event::actor).containsExactly(
                org.assertj.core.groups.Tuple.tuple("resume", "it-user"),
                org.assertj.core.groups.Tuple.tuple("pause", "it-user"));
        assertThat(ops.targetHistory(TARGET, STAFF).get(0).detail()).contains("1 waiting retries due now");
    }

    @Test
    void anAutomaticPauseIsAuditedToo() throws Exception {
        fake.failNext(Op.CREATE, ErrorClass.CONFIGURATION, false);
        Deposit d = draft("q2");
        service.submit(d.id(), JANE);
        assertThat(ops.targetHistory(TARGET, STAFF)).singleElement()
                .satisfies(e -> assertThat(e.actor()).isEqualTo("jane"))
                .satisfies(e -> assertThat(e.detail()).contains("scripted CONFIGURATION"));
    }

    @Test
    void staffReDriveAPermanentFailure() throws Exception {
        fake.failNext(Op.CREATE, ErrorClass.PERMANENT, false);
        Deposit d = draft("r1");
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.FAILED_PERMANENT);

        assertThatThrownBy(() -> service.retry(d.id(), JANE)).as("the depositor cannot").isInstanceOf(NotAllowedException.class);
        assertThatThrownBy(() -> ops.retry(d.id(), JANE)).isInstanceOf(NotStaffException.class);

        // the status page shows staff the error, history and a retry button
        Document s = page(staff(get("/deposit/" + d.id())), 200);
        assertThat(s.select("#staff-heading").text()).isEqualTo("For library staff");
        assertThat(s.select(".summary").text()).contains("PERMANENT: scripted PERMANENT", "jane@test.invalid");
        assertThat(s.select("table.history td").eachText()).contains("step VALIDATED", "jane");
        assertThat(page(get("/deposit/" + d.id()).with(user("jane")), 200).select("#staff-heading"))
                .as("the depositor does not see it").isEmpty();

        MvcResult r = redirect(post("/deposit/staff/deposits/" + d.id() + "/retry").param("back", "status"));
        assertThat(r.getResponse().getRedirectedUrl()).isEqualTo("/deposit/" + d.id());
        assertThat(r.getFlashMap().get("statusMessage").toString()).contains("now with library staff for review");
        assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(repo.events(d.id())).anySatisfy(e -> {
            assertThat(e.action()).isEqualTo("retry");
            assertThat(e.actor()).isEqualTo("it-user");
        });
    }

    @Test
    void someoneElsesRetryableDepositCannotBeRetriedByAnotherUser() throws Exception {
        fake.failNext(Op.CREATE, ErrorClass.RETRYABLE, false);
        Deposit d = draft("r2");
        service.submit(d.id(), JANE);
        assertThatThrownBy(() -> service.retry(d.id(), new Actor("mallory", "m@test.invalid", false)))
                .isInstanceOf(NotAllowedException.class);
        assertThat(service.retry(d.id(), JANE).state()).as("its owner may").isEqualTo(DepositState.SUBMITTED);
    }
}
