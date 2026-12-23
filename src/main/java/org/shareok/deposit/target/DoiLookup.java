package org.shareok.deposit.target;

import java.net.URI;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.shareok.deposit.target.DepositStatus.RemoteState;

/**
 * Optional target capability: find items the repository already holds with a given DOI, so the
 * same work is not deposited twice ("Duplicate check").
 */
public interface DoiLookup {

    /**
     * Items whose DOI equals {@code doi} (any form; compared case-insensitively after normalising).
     * An empty list means none was found among the items the lookup can see.
     *
     * @throws DepositTargetException if the repository could not be asked
     */
    List<ExistingItem> findByDoi(String doi);

    /**
     * The depositor's own items with this DOI, in any state (in their workspace, in review, archived
     * but restricted), in the given collections. This sees what {@link #findByDoi} cannot, without
     * the service needing reviewer or administrator rights. Edit-IRIs in {@code ignore} (the deposit
     * being checked) are skipped. Default: the target cannot tell.
     *
     * <p>{@code exhaustive} (the check before a deposit is sent): every one of the depositor's items
     * is looked at, or the call fails; "none found" is never returned for a search that stopped
     * early. Otherwise (drafts) the target may stop at a limit to stay quick, and then answers with
     * what it found so far.
     *
     * @throws DepositTargetException if the repository could not be asked, or {@code exhaustive} and
     *                                the search could not be completed
     */
    default List<ExistingItem> findDepositorItemsByDoi(String doi, String onBehalfOf, Collection<URI> collections,
                                                       Set<URI> ignore, boolean exhaustive) {
        return List.of();
    }

    /**
     * An item already in the repository. {@code url} is where a person can see it (null while it is
     * not published); {@code state} says whether it is published, in review or still in a workspace.
     */
    record ExistingItem(String identifier, String title, String url, RemoteState state) {
    }
}
