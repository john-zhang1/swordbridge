package org.shareok.deposit.service;

import java.net.URI;
import java.time.Instant;
import java.util.UUID;
import org.shareok.deposit.domain.DepositState;
import org.shareok.deposit.domain.PublicationRecord;
import org.shareok.deposit.target.DepositHandle;
import org.shareok.deposit.target.TargetId;

/** One deposit row. Immutable snapshot; change it through {@link DepositRepository}. */
public record Deposit(
        UUID id,
        TargetId targetId,
        String sourceUri,
        String doi,
        String depositorId,
        String depositorLogin,
        DepositState state,
        DepositState lastGoodState,
        PublicationRecord record,
        boolean rightsAttested,
        boolean metadataOnly,
        URI collectionIri,
        DepositHandle handle,
        String remoteIdentifier,
        int attempts,
        Instant nextAttemptAt,
        String lastErrorClass,
        String lastError,
        Instant createdAt,
        Instant updatedAt,
        Instant hiddenAt,
        String fallbackFor,
        Instant filesExpiredAt,
        String authorizedAs) {

    /** The staged files were deleted after the draft sat unused (retention); the depositor must re-upload. */
    public boolean filesExpired() {
        return filesExpiredAt != null;
    }

    /** Deposited through the designated fallback account on behalf of this researcher, or null. */
    public boolean viaFallback() {
        return fallbackFor != null;
    }

    public boolean hidden() {
        return hiddenAt != null;
    }

    /** The deposit's id doubles as the SWORD Slug, so the repository can be searched for it. */
    public String slug() {
        return id.toString();
    }
}
