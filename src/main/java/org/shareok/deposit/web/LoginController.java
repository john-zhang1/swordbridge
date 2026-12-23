package org.shareok.deposit.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import org.shareok.deposit.auth.DSpaceAuthenticationProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * The sign-in page: email and password of the person's repository (DSpace) account. Errors follow
 * the wizard's pattern (error summary linked to the field, "Error:" in the title); the email typed
 * is kept, the password never is.
 */
@Controller
public class LoginController {

    private static final Logger log = LoggerFactory.getLogger(LoginController.class);
    static final String ERROR = LoginController.class.getName() + ".error";
    static final String EMAIL = LoginController.class.getName() + ".email";
    static final String REPOSITORY = LoginController.class.getName() + ".repository";

    private final String helpUrl;
    private final CurrentRepository repository;

    public LoginController(@Value("${deposit.wizard.help-url:/deposit/help}") String helpUrl,
                           CurrentRepository repository) {
        this.helpUrl = helpUrl;
        this.repository = repository;
    }

    /** What went wrong on the last attempt: the field to link to and the message. */
    record Failure(String field, String message) implements java.io.Serializable {
    }

    @GetMapping("/deposit/login")
    public String login(Authentication auth, HttpServletRequest request, Model model) {
        if (auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken)) {
            return "redirect:/deposit";
        }
        FormErrors errors = new FormErrors();
        String email = "";
        String chosen = request.getParameter("repository"); // e.g. a VIVO button for one repository
        HttpSession session = request.getSession(false);
        if (session != null) {
            if (session.getAttribute(ERROR) instanceof Failure f) {
                errors.add(f.field(), f.message());
            }
            if (session.getAttribute(EMAIL) instanceof String e) {
                email = e;
            }
            if (session.getAttribute(REPOSITORY) instanceof String r) {
                chosen = r;
            }
            session.removeAttribute(ERROR);
            session.removeAttribute(EMAIL);
            session.removeAttribute(REPOSITORY);
        }
        java.util.List<org.shareok.deposit.target.TargetProfile> choices = repository.signInChoices();
        String selected = chosen;
        if (choices.stream().noneMatch(p -> p.id().equals(selected))) {
            chosen = repository.defaultId().value();
        }
        model.addAttribute("repositories", choices);
        model.addAttribute("selectedRepository", chosen);
        String finalChosen = chosen;
        // before sign-in, the pages name the repository selected on the form
        choices.stream().filter(p -> p.id().equals(finalChosen)).findFirst()
                .ifPresent(p -> RepositoryModel.add(model.asMap(), p));
        model.addAttribute("errors", errors);
        model.addAttribute("email", email);
        model.addAttribute("helpUrl", helpUrl);
        if (request.getParameterMap().containsKey("signedOut")) { // a bare "?signedOut" has no value
            model.addAttribute("statusMessage", "You have signed out.");
        }
        return "deposit/login";
    }

    /** The name of the repository chosen on the form (or the default), for failure messages. */
    private static String repoOf(HttpServletRequest request) {
        CurrentRepository r = org.springframework.web.context.support.WebApplicationContextUtils
                .getRequiredWebApplicationContext(request.getServletContext()).getBean(CurrentRepository.class);
        return r.signInChoices().stream().filter(p -> p.id().equals(request.getParameter("repository")))
                .findFirst().orElseGet(() -> r.profile(null)).name();
    }

    /** Spring Security's failure handler: remember why, then back to the form (POST-redirect-GET). */
    public static void onFailure(HttpServletRequest request, HttpServletResponse response, AuthenticationException e)
            throws IOException {
        Failure f = switch (e) {
            case DSpaceAuthenticationProvider.MissingFieldException m when "email".equals(m.field()) ->
                    new Failure("email", "Enter your email address");
            case DSpaceAuthenticationProvider.MissingFieldException m ->
                    new Failure("password", "Enter your password");
            case DSpaceAuthenticationProvider.ThrottledException t ->
                    new Failure("email", "Too many attempts to sign in. Wait 15 minutes, then try again");
            case BadCredentialsException b ->
                    new Failure("email", "The email address or password is not right. Use the same details as "
                            + "for signing in to " + repoOf(request));
            case AuthenticationServiceException s -> {
                log.warn("sign-in could not be checked: {}", s.getMessage());
                yield new Failure("email", repoOf(request) + " could not check your details just now. Please try "
                        + "again in a few minutes");
            }
            default -> new Failure("email", "You could not be signed in. Please try again");
        };
        HttpSession session = request.getSession();
        session.setAttribute(ERROR, f);
        String chosen = request.getParameter("repository");
        if (chosen != null && chosen.length() <= 100) {
            session.setAttribute(REPOSITORY, chosen);
        }
        String email = request.getParameter("email");
        if (email != null) {
            session.setAttribute(EMAIL, email.length() > 320 ? email.substring(0, 320) : email);
        }
        response.sendRedirect(request.getContextPath() + "/deposit/login");
    }
}
