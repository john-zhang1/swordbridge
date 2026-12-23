package org.shareok.deposit.files;

/** An upload refused by policy; the message is safe to show the user. */
public class RejectedFileException extends RuntimeException {
    public RejectedFileException(String message) {
        super(message);
    }
}
