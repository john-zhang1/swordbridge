package org.shareok.deposit.web;

import org.shareok.deposit.target.TargetProfile;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

/** Puts the current repository's name ({@code repo}) and description on every wizard page. */
@ControllerAdvice(assignableTypes = {WizardController.class, LoginController.class, StaffController.class})
public class RepositoryModel {

    private final CurrentRepository repository;

    public RepositoryModel(CurrentRepository repository) {
        this.repository = repository;
    }

    @ModelAttribute
    void repository(Model model, Authentication auth) {
        add(model.asMap(), repository.profile(auth instanceof AnonymousAuthenticationToken ? null : auth));
    }

    static void add(java.util.Map<String, Object> model, TargetProfile p) {
        model.put("repo", p.name());
        model.put("repoDescription", p.description());
        model.put("repoMetadataOnly", p.metadataOnly());
    }
}
