package org.shareok.deposit.vivo;

/** The URI is not in VIVO, or is in VIVO but is not a publication (bibo:Document). */
public class PublicationNotFoundException extends RuntimeException {
    public PublicationNotFoundException(String message) {
        super(message);
    }
}
