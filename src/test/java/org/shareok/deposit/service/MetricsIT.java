package org.shareok.deposit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shareok.deposit.domain.DepositState;
import org.shareok.deposit.domain.PublicationRecord;
import org.shareok.deposit.domain.PublicationRecord.Contributor;
import org.shareok.deposit.metrics.DepositGauges;
import org.shareok.deposit.service.DepositService.DraftInput;
import org.shareok.deposit.service.FakeDepositTarget.Op;
import org.shareok.deposit.target.DepositStatus.RemoteState;
import org.shareok.deposit.target.ErrorClass;
import org.shareok.deposit.target.TargetId;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * /actuator/prometheus: only the scrape account reaches it (and it reaches nothing else), and the
 * plan's metrics are there after real deposits, under the names the alert rules use
 * (ops/prometheus).
 */
@SpringBootTest
@AutoConfigureMockMvc
@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability // tests turn exporters off
@ActiveProfiles("it")
@TestPropertySource(properties = {"deposit.targets.location=classpath:it-targets/*.yaml",
        "deposit.vivo.namespace=https://vivo.example.edu/individual/",
        "deposit.metrics.refresh=1h"}) // the test refreshes the gauges itself
class MetricsIT {

    static final String SCRAPER = "prom-scraper";
    static final String SECRET = "scrape-" + UUID.randomUUID();

    @DynamicPropertySource
    static void scrapeAccount(DynamicPropertyRegistry r) throws IOException {
        Path f = Path.of("target", "it-metrics-" + UUID.randomUUID() + ".env").toAbsolutePath();
        Files.createDirectories(f.getParent());
        Files.writeString(f, "USERNAME=" + SCRAPER + "\nPASSWORD=" + SECRET + "\n");
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
        f.toFile().deleteOnExit();
        r.add("deposit.metrics.credential-ref", () -> "file:" + f);
    }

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

    @Autowired MockMvc mvc;
    @Autowired DepositService service;
    @Autowired DepositRepository repo;
    @Autowired FakeDepositTarget fake;
    @Autowired DepositGauges gauges;
    @Autowired DataSource dataSource;

    @BeforeEach
    void clean() {
        ItDatabaseGuard.wipe(dataSource);
        fake.reset();
    }

    @AfterEach
    void resume() {
        repo.resumeTarget(TARGET, "it");
    }

    @Test
    void onlyTheScrapeAccountReachesTheMetricsAndItReachesNothingElse() throws Exception {
        mvc.perform(get("/actuator/prometheus")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/prometheus").with(httpBasic(SCRAPER, "wrong"))).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/prometheus").with(httpBasic("it-user", "it-pass")))
                .andExpect(status().isForbidden()); // staff are people, not the scraper
        mvc.perform(get("/actuator/prometheus").with(user("mallory"))).andExpect(status().isForbidden());
        mvc.perform(get("/actuator/prometheus").with(httpBasic(SCRAPER, SECRET))).andExpect(status().isOk());

        mvc.perform(get("/deposit").with(httpBasic(SCRAPER, SECRET))).andExpect(status().isForbidden());
        mvc.perform(get("/api/deposits").with(httpBasic(SCRAPER, SECRET))).andExpect(status().isForbidden());
        mvc.perform(get("/deposit/staff").with(httpBasic(SCRAPER, SECRET))).andExpect(status().isForbidden());
        mvc.perform(get("/actuator/health")).andExpect(status().isOk()); // still public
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

    /** The scrape as series ("name{label="v",...}") to value. */
    Map<String, Double> scrape() throws Exception {
        String body = mvc.perform(get("/actuator/prometheus").with(httpBasic(SCRAPER, SECRET)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        Map<String, Double> out = new LinkedHashMap<>();
        for (String line : body.split("\n")) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            int sp = line.lastIndexOf(' ');
            out.put(line.substring(0, sp), Double.parseDouble(line.substring(sp + 1)));
        }
        return out;
    }

    /** The one series named {@code name} that has all of {@code labels} ("k=\"v\"" each). */
    static double value(Map<String, Double> scrape, String name, String... labels) {
        List<Map.Entry<String, Double>> hits = scrape.entrySet().stream()
                .filter(e -> e.getKey().startsWith(name + "{") || e.getKey().equals(name))
                .filter(e -> java.util.Arrays.stream(labels).allMatch(l -> e.getKey().contains(l)))
                .toList();
        assertThat(hits).as(name + " " + String.join(",", labels)).hasSize(1);
        return hits.get(0).getValue();
    }

    @Test
    void thePlansMetricsAreThereUnderTheNamesTheAlertsUse() throws Exception {
        // published, then archived; one permanent failure; one refused credential (pauses the target)
        Deposit ok = draft("m1");
        service.submit(ok.id(), JANE);
        fake.state = RemoteState.ARCHIVED;
        fake.identifier = "11244/1";
        service.refresh(ok.id(), Actor.WORKER);
        fake.reset();
        fake.failNext(Op.CREATE, ErrorClass.PERMANENT, false);
        Deposit failed = draft("m2");
        assertThat(service.submit(failed.id(), JANE).state()).isEqualTo(DepositState.FAILED_PERMANENT);
        fake.failNext(Op.CREATE, ErrorClass.CONFIGURATION, false);
        Deposit refused = draft("m3");
        assertThat(service.submit(refused.id(), JANE).state()).isEqualTo(DepositState.FAILED_RETRYABLE);
        new JdbcTemplate(dataSource).update("UPDATE deposit SET next_attempt_at = now() - interval '1 minute', "
                + "state_entered_at = now() - interval '2 hours' WHERE id = ?", refused.id());
        gauges.refresh();

        Map<String, Double> m = scrape();
        String t = "target=\"fake-target\"";
        // deposits by state and target, every state present (zeros included)
        assertThat(value(m, "deposit_deposits", t, "state=\"ARCHIVED\"")).isEqualTo(1);
        assertThat(value(m, "deposit_deposits", t, "state=\"FAILED_PERMANENT\"")).isEqualTo(1);
        assertThat(value(m, "deposit_deposits", t, "state=\"WITHDRAWN\"")).isZero();
        assertThat(m.keySet().stream().filter(k -> k.startsWith("deposit_deposits{") && k.contains(t)))
                .hasSize(DepositState.values().length);
        // time in each state, and the oldest waiting deposit per state
        assertThat(value(m, "deposit_state_duration_seconds_count", t, "state=\"SUBMITTED\"", "to=\"ARCHIVED\""))
                .isEqualTo(1);
        assertThat(value(m, "deposit_state_duration_seconds_count", t, "state=\"VALIDATED\"", "to=\"ENTRY_CREATED\""))
                .isEqualTo(1);
        assertThat(value(m, "deposit_state_oldest_age_seconds", t, "state=\"FAILED_RETRYABLE\"")).isBetween(7100.0, 7300.0);
        assertThat(value(m, "deposit_state_oldest_age_seconds", t, "state=\"FILES_SENT\"")).isZero();
        // failures by error class; the refusal paused the target
        assertThat(value(m, "deposit_failures_total", t, "error_class=\"PERMANENT\"", "outcome=\"permanent\""))
                .isEqualTo(1);
        assertThat(value(m, "deposit_failures_total", t, "error_class=\"CONFIGURATION\"", "outcome=\"retryable\""))
                .isEqualTo(1);
        assertThat(value(m, "deposit_target_pauses_total", t, "cause=\"refused\"")).isEqualTo(1);
        assertThat(value(m, "deposit_target_paused", t)).isEqualTo(1);
        // queue depth and the rest
        assertThat(value(m, "deposit_retries_due", t)).isEqualTo(1);
        assertThat(value(m, "deposit_gauges_refreshed_seconds"))
                .isCloseTo(java.time.Instant.now().getEpochSecond(), org.assertj.core.data.Offset.offset(60.0));
        assertThat(m.keySet()).anySatisfy(k -> assertThat(k).contains("application=\"swordbridge\""));
        // no personal data or ids in any label
        assertThat(String.join("\n", m.keySet())).doesNotContain("jane", "Paper m", ok.id().toString(), "11244");

        // staff resume: no longer paused at the next refresh
        repo.resumeTarget(TARGET, "it");
        gauges.refresh();
        assertThat(value(scrape(), "deposit_target_paused", t)).isZero();
    }
}
