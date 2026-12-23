package org.shareok.deposit.service;

/** A check that must pass before submitting could not be run; nothing was sent. Try again later. */
public class TargetUnavailableException extends RuntimeException {
    public TargetUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
