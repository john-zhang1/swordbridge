package org.shareok.deposit.service;

/** The actor may not touch this deposit. Reported as 404 so deposit ids cannot be probed. */
public class NotAllowedException extends RuntimeException {
    public NotAllowedException() {
        super("deposit not found");
    }
}
