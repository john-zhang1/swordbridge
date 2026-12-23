package org.shareok.deposit.auth;

import java.util.List;
import org.shareok.deposit.target.TargetId;
import org.shareok.deposit.target.TargetProfile;
import org.shareok.deposit.target.TargetRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.authentication.WebAuthenticationDetails;
import org.springframework.stereotype.Component;

/**
 * Sign-in with a repository (DSpace) account: the main way in. The email and password are checked
 * by the chosen repository's DSpace ({@code restApi} of its profile; the sign-in form offers every
 * target that has one, else {@code deposit.wizard.target}); the service never stores
 * either. Researchers without a repository account can't sign in this way; campus SSO will let them
 * in later, and they then deposit through the fallback account.
 */
@Component
public class DSpaceAuthenticationProvider implements AuthenticationProvider {

    /** Too many failed attempts (see {@link LoginThrottle}). */
    public static class ThrottledException extends AuthenticationException {
        public ThrottledException() {
            super("too many failed sign-in attempts");
        }
    }

    /** An empty email or password: refused here, not sent to the repository. */
    public static class MissingFieldException extends BadCredentialsException {
        private final String field;

        public MissingFieldException(String field) {
            super(field + " is empty");
            this.field = field;
        }

        public String field() {
            return field;
        }
    }

    private final TargetRegistry targets;
    private final DSpaceLoginClient client;
    private final LoginThrottle throttle;
    private final String configuredTarget;
    private final org.shareok.deposit.metrics.DepositMeters meters;

    public DSpaceAuthenticationProvider(TargetRegistry targets, DSpaceLoginClient client, LoginThrottle throttle,
                                        @Value("${deposit.wizard.target:}") String configuredTarget,
                                        org.shareok.deposit.metrics.DepositMeters meters) {
        this.meters = meters;
        this.targets = targets;
        this.client = client;
        this.throttle = throttle;
        this.configuredTarget = configuredTarget;
    }

    @Override
    public Authentication authenticate(Authentication auth) {
        String email = auth.getName() == null ? "" : auth.getName().strip();
        String password = auth.getCredentials() == null ? "" : auth.getCredentials().toString();
        if (email.isEmpty()) {
            throw new MissingFieldException("email");
        }
        if (password.isEmpty()) {
            throw new MissingFieldException("password");
        }
        // the repository chosen on the form when it is one people can sign in to, else the default
        TargetId target = targets.wizardTarget(configuredTarget);
        if (auth.getDetails() instanceof LoginDetails d && d.repository() != null) {
            TargetId chosen = new TargetId(d.repository());
            if (targets.profile(chosen).filter(p -> p.restApi() != null).isEmpty()) {
                throw new org.springframework.security.authentication.AuthenticationServiceException(
                        "unknown repository " + d.repository());
            }
            target = chosen;
        }
        TargetProfile profile = targets.profile(target).orElse(null);
        if (profile == null || profile.restApi() == null) {
            return null; // this target has no REST API to check passwords against
        }
        String address = auth.getDetails() instanceof WebAuthenticationDetails d ? d.getRemoteAddress() : null;
        if (!throttle.allowed(email, address)) {
            meters.login("throttled");
            throw new ThrottledException();
        }
        DSpaceAccount account;
        try {
            account = client.login(target.value(), profile.restApi(), profile.requestTimeout(), email, password);
        } catch (BadCredentialsException e) {
            throttle.failed(email, address);
            meters.login("failure");
            throw e;
        }
        throttle.succeeded(email);
        meters.login("success");
        UsernamePasswordAuthenticationToken out = UsernamePasswordAuthenticationToken.authenticated(account, null,
                List.of(new SimpleGrantedAuthority("ROLE_DEPOSITOR")));
        out.setDetails(auth.getDetails());
        return out;
    }

    @Override
    public boolean supports(Class<?> type) {
        return UsernamePasswordAuthenticationToken.class.isAssignableFrom(type);
    }
}
