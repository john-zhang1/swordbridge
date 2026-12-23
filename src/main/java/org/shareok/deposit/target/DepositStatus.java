package org.shareok.deposit.target;

import java.util.List;

/**
 * Where a deposit stands in the repository. {@code fileNames} lists the files the repository holds;
 * {@code identifier} is the persistent identifier (DSpace: the handle) once archived, else null.
 */
public record DepositStatus(RemoteState state, String stateUri, List<String> fileNames, String identifier) {

    public DepositStatus {
        fileNames = List.copyOf(fileNames);
    }

    public enum RemoteState {
        /** Still in the depositor's workspace: not completed, or sent back by a reviewer. */
        IN_PROGRESS,
        IN_REVIEW,
        ARCHIVED,
        WITHDRAWN,
        /** The repository no longer knows the deposit (deleted or expunged). */
        GONE,
        UNKNOWN
    }
}
