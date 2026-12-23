package org.shareok.deposit.authz;

/** The signed-in person is not an author of the publication, nor its proxy or library staff. */
public class NotAnAuthorException extends RuntimeException {
    public NotAnAuthorException(String message) {
        super(message);
    }
}
