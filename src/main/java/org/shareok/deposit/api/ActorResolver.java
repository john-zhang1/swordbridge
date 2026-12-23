package org.shareok.deposit.api;

import org.shareok.deposit.DepositProperties;
import org.shareok.deposit.auth.DSpaceAccount;
import org.shareok.deposit.service.Actor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

/**
 * Maps the signed-in user to an {@link Actor}.
 * <ul>
 *   <li>A repository (DSpace) account: the depositor id is the EPerson's uuid on that repository,
 *       and its email is sent as On-Behalf-Of.</li>
 *   <li>The local dev user (tests, development): its repository login comes from
 *       {@code deposit.dev-user.repository-login}.</li>
 * </ul>
 * Campus SSO (later) adds a third kind, matched to an EPerson by email or netid.
 */
@Component
public class ActorResolver {

    private final DepositProperties props;
    private final org.shareok.deposit.authz.AuthorizationProperties authz;

    public ActorResolver(DepositProperties props, org.shareok.deposit.authz.AuthorizationProperties authz) {
        this.props = props;
        this.authz = authz;
    }

    public Actor resolve(Authentication auth) {
        boolean staff = auth.getAuthorities().stream().anyMatch(a -> "ROLE_STAFF".equals(a.getAuthority()));
        if (auth.getPrincipal() instanceof DSpaceAccount a) {
            // library staff: listed in deposit.authorization.staff-logins
            return new Actor(a.actorId(), a.email(), staff || authz.isStaff(a.email()), a.displayName(), a.orcid());
        }
        String login = null;
        String name = null;
        String orcid = null;
        if (props.devUser() != null && auth.getName().equals(props.devUser().username())) {
            login = props.devUser().repositoryLogin();
            name = props.devUser().displayName();
            orcid = props.devUser().orcid();
        }
        return new Actor(auth.getName(), login, staff || authz.isStaff(login), name, orcid);
    }

    /** What the header shows after "Signed in as". */
    public String label(Authentication auth) {
        Actor a = resolve(auth);
        return a.displayName() == null || a.displayName().isBlank() ? auth.getName() : a.displayName();
    }
}
