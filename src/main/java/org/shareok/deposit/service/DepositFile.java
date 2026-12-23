package org.shareok.deposit.service;

import java.time.Instant;
import java.util.UUID;

public record DepositFile(UUID id, UUID depositId, String filename, String contentType, long sizeBytes, String md5,
                          String storageKey, int sendAttempts, Instant sentAt) {

    public boolean sent() {
        return sentAt != null;
    }
}
