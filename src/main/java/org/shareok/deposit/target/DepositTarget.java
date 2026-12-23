package org.shareok.deposit.target;

/**
 * A repository the service can deposit into. The core never contains
 * repository-specific logic: a second SWORD v2 repository is a new {@link TargetProfile} and, only if
 * it behaves differently, a small subclass of the SWORD v2 adapter.
 *
 * <p>Every method throws {@link DepositTargetException} with an {@link ErrorClass} that tells the
 * orchestrator whether to retry, pause the target, or give up.
 */
public interface DepositTarget {

    TargetId id();

    /** Collections, accepted packaging and limits, from the target's service document. */
    ServiceDescription describe();

    /**
     * What {@code onBehalfOf} may deposit to: the collections both the service account and that user
     * may submit to. Empty if the repository has no such user. Targets without per-user answers
     * return {@link #describe()}.
     */
    default java.util.Optional<ServiceDescription> describeFor(String onBehalfOf) {
        return java.util.Optional.of(describe());
    }

    /** Create the item with metadata only, left in progress (not yet handed to reviewers). */
    DepositHandle createDeposit(DepositRequest request);

    /** Add one file to an in-progress deposit. */
    void addFile(DepositHandle handle, StagedFile file, String onBehalfOf);

    /** Finish the deposit: the repository moves it into review. */
    void complete(DepositHandle handle, String onBehalfOf);

    /** Where the deposit stands in the repository, the files it holds, and its identifier once archived. */
    DepositStatus status(DepositHandle handle, String onBehalfOf);

    /** Delete a deposit that has not been completed. Deleting one that is already gone succeeds. */
    void withdraw(DepositHandle handle, String onBehalfOf);
}
