package org.shareok.deposit.credentials;

/** A credential could not be resolved. Messages name the reference and the reason, never the secret. */
public class CredentialException extends RuntimeException {

    public CredentialException(String message) {
        super(message);
    }
}
