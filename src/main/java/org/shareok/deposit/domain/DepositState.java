package org.shareok.deposit.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * The deposit state machine.
 *
 * <pre>
 * DRAFT -> VALIDATED -> ENTRY_CREATED -> FILES_SENT -> SUBMITTED -> ARCHIVED -> LINKED
 * side exits: FAILED_RETRYABLE (back to the last good state), FAILED_PERMANENT (staff action),
 *             REJECTED (reviewer declined in the repository; staff can put a wrongly rejected one back
 *             to SUBMITTED), WITHDRAWN (user cancelled before SUBMITTED)
 * </pre>
 */
public enum DepositState {
    DRAFT,
    VALIDATED,
    ENTRY_CREATED,
    FILES_SENT,
    SUBMITTED,
    ARCHIVED,
    LINKED,
    FAILED_RETRYABLE,
    FAILED_PERMANENT,
    REJECTED,
    WITHDRAWN;

    /** States a failed deposit may be resumed from: the "last good state" of a send step. */
    public static final Set<DepositState> RESUMABLE = EnumSet.of(VALIDATED, ENTRY_CREATED, FILES_SENT);

    /**
     * Finished as far as the depositor is concerned: these may be hidden from "My deposits".
     * Anything still in progress or with library staff stays visible: the list is where the
     * depositor follows it.
     */
    public static final Set<DepositState> HIDEABLE = EnumSet.of(WITHDRAWN, REJECTED, ARCHIVED, LINKED);

    /** Deposits in these states no longer hold the (target, source URI) / (target, DOI) slot. */
    public static final Set<DepositState> INACTIVE = EnumSet.of(WITHDRAWN, REJECTED);

    private static final Map<DepositState, Set<DepositState>> NEXT = Map.ofEntries(
            Map.entry(DRAFT, EnumSet.of(VALIDATED, WITHDRAWN)),
            Map.entry(VALIDATED, EnumSet.of(DRAFT, ENTRY_CREATED, FAILED_RETRYABLE, FAILED_PERMANENT, WITHDRAWN)),
            Map.entry(ENTRY_CREATED, EnumSet.of(FILES_SENT, FAILED_RETRYABLE, FAILED_PERMANENT, WITHDRAWN)),
            Map.entry(FILES_SENT, EnumSet.of(SUBMITTED, FAILED_RETRYABLE, FAILED_PERMANENT, WITHDRAWN)),
            Map.entry(SUBMITTED, EnumSet.of(ARCHIVED, REJECTED)),
            Map.entry(ARCHIVED, EnumSet.of(LINKED)),
            Map.entry(LINKED, EnumSet.noneOf(DepositState.class)),
            Map.entry(FAILED_RETRYABLE, EnumSet.of(VALIDATED, ENTRY_CREATED, FILES_SENT, FAILED_PERMANENT, WITHDRAWN)),
            Map.entry(FAILED_PERMANENT, EnumSet.of(VALIDATED, ENTRY_CREATED, FILES_SENT, WITHDRAWN)),
            // only library staff, when the repository still has the item in review or archived
            Map.entry(REJECTED, EnumSet.of(SUBMITTED)),
            Map.entry(WITHDRAWN, EnumSet.noneOf(DepositState.class)));

    public boolean canMoveTo(DepositState next) {
        return NEXT.get(this).contains(next);
    }

    /** The user may still cancel: nothing has been handed to repository reviewers yet. */
    public boolean isWithdrawable() {
        return canMoveTo(WITHDRAWN);
    }

    /** Metadata and files may still be edited. */
    public boolean isEditable() {
        return this == DRAFT || this == VALIDATED;
    }

    public boolean isTerminal() {
        return NEXT.get(this).isEmpty();
    }
}
