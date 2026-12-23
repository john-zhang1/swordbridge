package org.shareok.deposit.authz;

import java.util.Locale;
import org.shareok.deposit.service.Actor;
import org.shareok.deposit.vivo.VivoPublication;
import org.springframework.stereotype.Component;

/**
 * Plan 7.4: a person may deposit a publication only if they are one of its VIVO authors, or hold a
 * proxy or library-staff role. A signed-in account matches a VIVO author by email (the repository
 * account's email against the person's vCard emails, ignoring case) or by ORCID iD.
 */
@Component
public class AuthorshipPolicy {

    /** Why someone may deposit a publication; recorded on the deposit and in the audit trail. */
    public record Basis(Kind kind, String personUri) {
        public enum Kind { AUTHOR, PROXY, STAFF }

        /** "author https://…/p2", "proxy https://…/p2", "staff". */
        public String describe() {
            return kind.name().toLowerCase(Locale.ROOT) + (personUri == null ? "" : " " + personUri);
        }

        /** An author's or proxy's right depends on VIVO's authors, so submit checks it again. */
        public boolean dependsOnVivo() {
            return kind != Kind.STAFF;
        }
    }

    private final AuthorizationProperties props;

    public AuthorshipPolicy(AuthorizationProperties props) {
        this.props = props;
    }

    /** Staff by configuration (or an already staff actor, e.g. the worker). */
    public boolean isStaff(Actor actor) {
        return actor.staff() || props.isStaff(actor.repositoryLogin());
    }

    /**
     * @throws NotAnAuthorException if none of the rules lets {@code actor} deposit {@code pub}
     */
    public Basis authorize(Actor actor, VivoPublication pub) {
        String email = actor.repositoryLogin() == null ? null : actor.repositoryLogin().strip().toLowerCase(Locale.ROOT);
        String orcid = actor.orcid() == null ? null : actor.orcid().strip();
        for (VivoPublication.Author a : pub.authors()) {
            boolean sameEmail = email != null && a.emails().contains(email);
            boolean sameOrcid = orcid != null && !orcid.isEmpty() && orcid.equalsIgnoreCase(a.orcid());
            if (sameEmail || sameOrcid) {
                return new Basis(Basis.Kind.AUTHOR, a.personUri());
            }
        }
        java.util.Set<String> proxied = props.proxiedPeople(actor.repositoryLogin());
        for (VivoPublication.Author a : pub.authors()) {
            if (proxied.contains(a.personUri())) {
                return new Basis(Basis.Kind.PROXY, a.personUri());
            }
        }
        if (isStaff(actor)) {
            return new Basis(Basis.Kind.STAFF, null);
        }
        throw new NotAnAuthorException("Only the publication's authors can deposit it. VIVO does not list you ("
                + (email == null ? "no email" : email) + (orcid == null || orcid.isEmpty() ? "" : ", ORCID " + orcid)
                + ") as one of its authors.");
    }
}
