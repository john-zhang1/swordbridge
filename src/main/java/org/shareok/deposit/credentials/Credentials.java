package org.shareok.deposit.credentials;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * A repository login. {@link #toString()} never shows the password, so a credential that ends up in
 * a log line, exception message or debugger view stays redacted.
 */
public final class Credentials {

    private final String username;
    private final String password;

    public Credentials(String username, String password) {
        if (username == null || username.isBlank() || password == null || password.isEmpty()) {
            throw new IllegalArgumentException("username and password are required");
        }
        this.username = username;
        this.password = password;
    }

    public String username() {
        return username;
    }

    /**
     * The raw password, only for building the outgoing request of a service that does not use HTTP
     * Basic (VIVO's SPARQL API takes it as a form field). Never log or store it.
     */
    public String password() {
        return password;
    }

    /** The value of an HTTP Basic Authorization header. */
    public String basicAuthorization() {
        String raw = username + ":" + password;
        return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String toString() {
        return "Credentials[username=" + username + ", password=<redacted>]";
    }
}
