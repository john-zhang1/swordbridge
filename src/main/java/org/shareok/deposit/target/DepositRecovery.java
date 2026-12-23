package org.shareok.deposit.target;

import java.net.URI;
import java.util.List;

/**
 * Optional target capability: find in-progress or completed deposits of a publication, so an entry
 * creation whose outcome is unknown (timeout, or DSpace's ambiguous 500) can be adopted instead of
 * created again ("Idempotency and duplicates").
 */
public interface DepositRecovery {

    /**
     * Deposits in {@code collection} that {@code onBehalfOf} (or the service account) made of the
     * publication with source URI {@code sourceUri}. The caller removes the ones it already knows.
     *
     * @throws DepositTargetException if the repository could not be asked
     */
    List<DepositHandle> findDeposits(URI collection, String sourceUri, String onBehalfOf);
}
