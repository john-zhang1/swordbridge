package org.shareok.deposit.service;

import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Checks at startup that the role the service connects as can only add to the audit trail (plan
 * 7.7): it must not own {@code deposit_event} (or be a member of its owner), nor hold TRUNCATE,
 * UPDATE or DELETE on it. With {@code deposit.audit.require-append-only=true} (the default) a
 * failed check stops the service; otherwise it is logged as an ALERT.
 */
@Component
public class AuditTrailGuard implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AuditTrailGuard.class);

    private final JdbcClient jdbc;
    private final boolean required;

    public AuditTrailGuard(JdbcClient jdbc, @Value("${deposit.audit.require-append-only:true}") boolean required) {
        this.jdbc = jdbc;
        this.required = required;
    }

    /** What the connected role could do to the audit trail beyond SELECT and INSERT; empty when protected. */
    public List<String> excessPrivileges() {
        return jdbc.sql("""
                SELECT current_user AS who,
                       (SELECT rolsuper FROM pg_roles WHERE rolname = current_user) AS superuser,
                       pg_has_role(current_user, t.tableowner, 'MEMBER') AS owner,
                       has_table_privilege(current_user, 'deposit_event', 'TRUNCATE') AS can_truncate,
                       has_table_privilege(current_user, 'deposit_event', 'UPDATE') AS can_update,
                       has_table_privilege(current_user, 'deposit_event', 'DELETE') AS can_delete
                FROM pg_tables t WHERE t.schemaname = 'public' AND t.tablename = 'deposit_event'""")
                .query((rs, n) -> {
                    List<String> out = new ArrayList<>();
                    String who = rs.getString("who");
                    if (rs.getBoolean("superuser")) {
                        out.add(who + " is a superuser");
                    }
                    if (rs.getBoolean("owner")) {
                        out.add(who + " owns deposit_event (or is a member of its owner)");
                    }
                    for (String p : List.of("truncate", "update", "delete")) {
                        if (rs.getBoolean("can_" + p)) {
                            out.add(who + " may " + p.toUpperCase() + " deposit_event");
                        }
                    }
                    return out;
                }).single();
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> excess = excessPrivileges();
        if (excess.isEmpty()) {
            log.info("audit trail: append-only for the runtime database role");
            return;
        }
        String msg = "the audit trail is not protected: " + String.join("; ", excess)
                + ". Connect as a separate runtime role (README \"Database roles\").";
        if (required) {
            throw new IllegalStateException(msg + " Refusing to start (deposit.audit.require-append-only=true).");
        }
        log.error("ALERT {}", msg);
    }
}
