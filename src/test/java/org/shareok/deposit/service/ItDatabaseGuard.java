package org.shareok.deposit.service;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/** Integration tests wipe tables: refuse to run against anything but a *_test database. */
final class ItDatabaseGuard {

    private ItDatabaseGuard() {
    }

    static void wipe(DataSource ds) {
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        String db = jdbc.queryForObject("SELECT current_database()", String.class);
        if (db == null || !db.endsWith("_test")) {
            throw new IllegalStateException("refusing to wipe database '" + db + "': integration tests need *_test");
        }
        // TRUNCATE bypasses the append-only row trigger on deposit_event, which is what tests need.
        // The runtime role the tests run as may not TRUNCATE (that is the point), so the owner does it.
        String sql = "TRUNCATE deposit, deposit_file, deposit_event, target_pause";
        String owner = System.getenv("DEPOSIT_DB_OWNER_USER");
        if (owner == null || owner.isBlank()) {
            jdbc.execute(sql); // single-role setup: the tests run as the owner
            return;
        }
        String url = jdbc.execute((java.sql.Connection c) -> c.getMetaData().getURL());
        try (Connection c = DriverManager.getConnection(url, owner, System.getenv("DEPOSIT_DB_OWNER_PASSWORD"));
             Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("could not wipe " + db + " as " + owner + ": " + e.getMessage(), e);
        }
    }

    /** The owner's credentials are configured, so the tests run as a separate runtime role. */
    static boolean separateRoles() {
        String owner = System.getenv("DEPOSIT_DB_OWNER_USER");
        return owner != null && !owner.isBlank() && !owner.equals(System.getenv("DEPOSIT_DB_USER"));
    }
}
