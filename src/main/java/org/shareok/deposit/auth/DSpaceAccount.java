package org.shareok.deposit.auth;

import java.io.Serializable;
import java.util.UUID;
import org.springframework.security.core.AuthenticatedPrincipal;

/**
 * A person signed in with their repository (DSpace) account. Only who they are is kept, in the HTTP
 * session: never their password, and never DSpace's token, which is logged out straight after the
 * login check.
 *
 * @param targetId the deposit target whose DSpace checked the password
 * @param uuid     the EPerson's uuid (stable even if the email changes)
 * @param email    the EPerson email: what is sent as On-Behalf-Of
 * @param netid    the EPerson netid (LDAP/SSO login name), or null
 * @param displayName "First Last" from the EPerson, or the email if DSpace has no name
 * @param orcid    the EPerson's ORCID iD (DSpace ORCID integration), or null
 */
public record DSpaceAccount(String targetId, UUID uuid, String email, String netid, String displayName, String orcid)
        implements AuthenticatedPrincipal, Serializable {

    /** The depositor id recorded on deposits: per repository, by EPerson uuid. */
    public String actorId() {
        return "dspace:" + targetId + ":" + uuid;
    }

    @Override
    public String getName() {
        return email;
    }
}
