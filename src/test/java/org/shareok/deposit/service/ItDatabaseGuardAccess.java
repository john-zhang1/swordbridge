package org.shareok.deposit.service;

import javax.sql.DataSource;

/** Public access to {@link ItDatabaseGuard} for integration tests in other packages. */
public final class ItDatabaseGuardAccess {

    private ItDatabaseGuardAccess() {
    }

    public static void wipe(DataSource ds) {
        ItDatabaseGuard.wipe(ds);
    }
}
