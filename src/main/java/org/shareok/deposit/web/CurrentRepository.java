package org.shareok.deposit.web;

import java.util.List;
import org.shareok.deposit.auth.DSpaceAccount;
import org.shareok.deposit.target.TargetId;
import org.shareok.deposit.target.TargetProfile;
import org.shareok.deposit.target.TargetRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * Which repository the wizard is working with: the one the person signed in to (their account
 * belongs to it), else {@code deposit.wizard.target} (or the only configured one). Its profile's
 * {@code name} is what every page says.
 */
@Component
public class CurrentRepository {

    private final TargetRegistry targets;
    private final String configured;

    public CurrentRepository(TargetRegistry targets, @Value("${deposit.wizard.target:}") String configured) {
        this.targets = targets;
        this.configured = configured;
    }

    public TargetId id(Authentication auth) {
        if (auth != null && auth.getPrincipal() instanceof DSpaceAccount a) {
            return new TargetId(a.targetId());
        }
        return defaultId();
    }

    public TargetId defaultId() {
        return targets.wizardTarget(configured);
    }

    public TargetProfile profile(Authentication auth) {
        TargetId id = id(auth);
        return targets.profile(id).orElseThrow(() -> new IllegalStateException("no profile for target " + id));
    }

    /** For the request being handled (exception handlers, which get no Authentication argument). */
    public TargetProfile current() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return profile(auth instanceof AnonymousAuthenticationToken ? null : auth);
    }

    /** Repositories people can sign in to (their profile has a REST API), in id order. */
    public List<TargetProfile> signInChoices() {
        return targets.all().stream().map(t -> targets.profile(t.id()).orElse(null))
                .filter(p -> p != null && p.restApi() != null).toList();
    }
}
