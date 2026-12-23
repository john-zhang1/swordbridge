package org.shareok.deposit.credentials;

/**
 * Resolves a target profile's {@code credentialRef} to a login, per call. Never
 * writes the secret to disk, the database or logs.
 */
public interface CredentialProvider {

    Credentials resolve(String credentialRef);
}
