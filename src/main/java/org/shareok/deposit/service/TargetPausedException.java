package org.shareok.deposit.service;

public class TargetPausedException extends RuntimeException {
    public TargetPausedException(String message) {
        super(message);
    }
}
