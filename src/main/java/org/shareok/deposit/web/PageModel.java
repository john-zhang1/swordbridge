package org.shareok.deposit.web;

import java.time.Duration;
import org.shareok.deposit.api.ActorResolver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

/**
 * On every signed-in page: the help link (SC 3.2.6, same place on every page), the session length
 * for the time-out warning, who is signed in, and whether they are staff (the header's Staff link).
 */
@ControllerAdvice(assignableTypes = {WizardController.class, StaffController.class})
public class PageModel {

    private final ActorResolver actors;
    private final Duration sessionTimeout;
    private final String helpUrl;

    public PageModel(ActorResolver actors,
                     @Value("${server.servlet.session.timeout:30m}") Duration sessionTimeout,
                     @Value("${deposit.wizard.help-url:/deposit/help}") String helpUrl) {
        this.actors = actors;
        this.sessionTimeout = sessionTimeout;
        this.helpUrl = helpUrl;
    }

    @ModelAttribute
    void common(Model model, Authentication auth) {
        model.addAttribute("helpUrl", helpUrl);
        boolean signedIn = auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken);
        if (signedIn) {
            // the timeout warning only makes sense with a session to keep (help is also public)
            model.addAttribute("sessionTimeoutSeconds", sessionTimeout.toSeconds());
            model.addAttribute("signedInAs", actors.label(auth));
            model.addAttribute("isStaff", actors.resolve(auth).staff());
        }
    }
}
