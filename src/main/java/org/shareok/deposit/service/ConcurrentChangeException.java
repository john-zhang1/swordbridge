package org.shareok.deposit.service;

/** The deposit's state changed under us (another request or worker got there first). */
public class ConcurrentChangeException extends RuntimeException {
    public ConcurrentChangeException(String message) {
        super(message);
    }
}
