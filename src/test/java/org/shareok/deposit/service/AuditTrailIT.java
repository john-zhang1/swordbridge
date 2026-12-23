package org.shareok.deposit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

/**
 * The audit trail against the runtime role the service connects as (plan 7.7): it may add events,
 * and nothing else: no TRUNCATE, UPDATE, DELETE, ALTER or DROP TRIGGER. Needs the two-role setup
 * (DEPOSIT_DB_OWNER_* set, DEPOSIT_DB_USER the runtime role); skipped otherwise.
 */
@SpringBootTest
@ActiveProfiles("it")
@TestPropertySource(properties = {"deposit.targets.location=classpath:it-targets/*.yaml",
        "deposit.vivo.namespace=https://vivo.example.edu/individual/"})
class AuditTrailIT {

    @Autowired DataSource dataSource;
    @Autowired DepositRepository repo;
    @Autowired AuditTrailGuard guard;

    JdbcTemplate app;

    @BeforeEach
    void setUp() {
        Assumptions.assumeTrue(ItDatabaseGuard.separateRoles(), "single database role: nothing to check");
        ItDatabaseGuard.wipe(dataSource);
        app = new JdbcTemplate(dataSource);
    }

    DataSource owner() {
        String url = app.execute((java.sql.Connection c) -> c.getMetaData().getURL());
        return new DriverManagerDataSource(url, System.getenv("DEPOSIT_DB_OWNER_USER"),
                System.getenv("DEPOSIT_DB_OWNER_PASSWORD"));
    }

    @Test
    void theRuntimeRoleIsNotTheOwner() {
        assertThat(app.queryForObject("SELECT current_user", String.class)).isEqualTo(System.getenv("DEPOSIT_DB_USER"));
        assertThat(guard.excessPrivileges()).isEmpty();
        assertThat(new AuditTrailGuard(JdbcClient.create(owner()), true).excessPrivileges())
                .as("the owner is what the guard refuses").isNotEmpty()
                .anySatisfy(s -> assertThat(s).contains("owns deposit_event"));
        assertThatThrownBy(() -> new AuditTrailGuard(JdbcClient.create(owner()), true).run(null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Refusing to start");
    }

    @Test
    void eventsCanBeAddedButNeverChangedOrRemoved() {
        UUID id = UUID.randomUUID();
        repo.event(id, "it", "probe", null, null, "ok", "first");
        assertThat(repo.eventSummaries(id)).containsExactly("probe: - -> - ok");

        for (String sql : new String[] {
                "TRUNCATE deposit_event",
                "UPDATE deposit_event SET outcome = 'x'",
                "DELETE FROM deposit_event",
                "ALTER TABLE deposit_event DISABLE TRIGGER deposit_event_no_update",
                "DROP TRIGGER deposit_event_no_update ON deposit_event"}) {
            assertThatThrownBy(() -> app.execute(sql)).as(sql).rootCause()
                    .hasMessageMatching("(?s).*(permission denied|must be owner).*");
        }
        // A GRANT without the grant option is only a warning ("no privileges were granted"): check its effect.
        app.execute("GRANT TRUNCATE, UPDATE, DELETE ON deposit_event TO PUBLIC");
        assertThat(app.queryForObject("SELECT has_table_privilege('public', 'deposit_event', 'TRUNCATE') "
                + "OR has_table_privilege(current_user, 'deposit_event', 'UPDATE')", Boolean.class)).isFalse();
        assertThat(repo.eventSummaries(id)).as("still there").containsExactly("probe: - -> - ok");
    }

    @Test
    void depositsAreNeverDeletedAndNothingElseIsReachable() {
        assertThatThrownBy(() -> app.execute("DELETE FROM deposit")).rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> app.queryForObject("SELECT count(*) FROM flyway_schema_history", Integer.class))
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> app.execute("CREATE TABLE sneaky (x int)")).rootCause().hasMessageContaining("permission denied");
    }

    @Test
    void theRowTriggerStillGuardsAgainstTheOwnerToo() {
        JdbcTemplate own = new JdbcTemplate(owner());
        UUID id = UUID.randomUUID();
        repo.event(id, "it", "probe", null, null, "ok", null);
        assertThatThrownBy(() -> own.update("UPDATE deposit_event SET outcome = 'x' WHERE deposit_id = ?", id))
                .rootCause().hasMessageContaining("append-only");
    }
}
