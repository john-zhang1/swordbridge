package org.shareok.deposit.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.shareok.deposit.credentials.CredentialException;
import org.shareok.deposit.credentials.CredentialProvider;
import org.shareok.deposit.credentials.Credentials;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.stereotype.Component;

/**
 * The monitoring system's scrape account for {@code /actuator/prometheus} (HTTP Basic). Its
 * login is a credential reference, {@code deposit.metrics.credential-ref} (e.g. {@code env:DEPOSIT_METRICS}),
 * read on each scrape, so rotating it needs no restart. It gets only
 * {@code ROLE_METRICS}, which reaches the metrics and nothing else ({@code SecurityConfig}). Unset:
 * the metrics endpoint answers no one.
 */
@Component
public class MetricsScrapeAuthenticationProvider implements AuthenticationProvider {

    public static final String ROLE = "ROLE_METRICS";
    private static final Logger log = LoggerFactory.getLogger(MetricsScrapeAuthenticationProvider.class);

    private final String credentialRef;
    private final CredentialProvider credentials;

    public MetricsScrapeAuthenticationProvider(@Value("${deposit.metrics.credential-ref:}") String credentialRef,
                                               CredentialProvider credentials) {
        this.credentialRef = credentialRef == null ? "" : credentialRef.strip();
        this.credentials = credentials;
    }

    public boolean configured() {
        return !credentialRef.isEmpty();
    }

    @Override
    public Authentication authenticate(Authentication auth) {
        if (!configured() || auth.getName() == null) {
            return null;
        }
        Credentials c;
        try {
            c = credentials.resolve(credentialRef);
        } catch (CredentialException e) {
            log.warn("metrics scrape account unavailable: {}", e.getMessage());
            return null;
        }
        if (!auth.getName().equals(c.username())) {
            return null; // a person: the next provider decides
        }
        String given = auth.getCredentials() == null ? "" : auth.getCredentials().toString();
        if (!MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), c.password().getBytes(StandardCharsets.UTF_8))) {
            throw new BadCredentialsException("bad metrics credentials");
        }
        return UsernamePasswordAuthenticationToken.authenticated(c.username(), null,
                List.of(new SimpleGrantedAuthority(ROLE)));
    }

    @Override
    public boolean supports(Class<?> type) {
        return UsernamePasswordAuthenticationToken.class.isAssignableFrom(type);
    }
}
