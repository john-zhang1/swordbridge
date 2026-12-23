package org.shareok.deposit.auth;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.web.authentication.WebAuthenticationDetails;

/** The client address (for {@link LoginThrottle}) plus the repository chosen on the sign-in form. */
public class LoginDetails extends WebAuthenticationDetails {

    private final String repository;

    public LoginDetails(HttpServletRequest request) {
        super(request);
        String r = request.getParameter("repository");
        this.repository = r == null || r.isBlank() ? null : r.strip();
    }

    /** The target id chosen on the form, or null (then the default repository). */
    public String repository() {
        return repository;
    }
}
