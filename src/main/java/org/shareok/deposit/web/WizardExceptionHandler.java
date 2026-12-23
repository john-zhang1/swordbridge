package org.shareok.deposit.web;

import org.shareok.deposit.domain.IllegalTransitionException;
import org.shareok.deposit.service.NotAllowedException;
import org.shareok.deposit.vivo.PublicationNotFoundException;
import org.shareok.deposit.vivo.VivoIri;
import org.shareok.deposit.vivo.VivoNotConfiguredException;
import org.shareok.deposit.vivo.VivoReadException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.servlet.ModelAndView;

/** Plain-language problem pages for the wizard (the REST API keeps its own JSON problem details). */
@ControllerAdvice(basePackageClasses = WizardController.class)
public class WizardExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(WizardExceptionHandler.class);

    private final CurrentRepository repository;

    public WizardExceptionHandler(CurrentRepository repository) {
        this.repository = repository;
    }

    private String repo() {
        return repository.current().name();
    }

    private ModelAndView page(HttpStatus status, String heading, String message) {
        ModelAndView mv = new ModelAndView("deposit/problem", status);
        mv.addObject("problemHeading", heading);
        mv.addObject("problemMessage", message);
        mv.addObject("helpUrl", "/deposit/help");
        RepositoryModel.add(mv.getModel(), repository.current());
        return mv;
    }

    @ExceptionHandler(NotAllowedException.class)
    ModelAndView notFound() {
        return page(HttpStatus.NOT_FOUND, "Deposit not found",
                "We could not find that deposit. It may belong to someone else, or the link may be wrong.");
    }

    @ExceptionHandler(org.shareok.deposit.service.NotStaffException.class)
    ModelAndView notStaff() {
        return page(HttpStatus.FORBIDDEN, "Library staff only",
                "This page is for library staff. If you are library staff, ask for your account to be added.");
    }

    @ExceptionHandler(VivoIri.InvalidPublicationUriException.class)
    ModelAndView badLink() {
        return page(HttpStatus.BAD_REQUEST, "This link does not point to a VIVO publication",
                "Open the publication in VIVO and use its Deposit to " + repo() + " button.");
    }

    @ExceptionHandler(PublicationNotFoundException.class)
    ModelAndView notAPublication() {
        return page(HttpStatus.NOT_FOUND, "Publication not found in VIVO",
                "VIVO does not have this publication, or it is not a publication that can be deposited.");
    }

    @ExceptionHandler(VivoReadException.class)
    ModelAndView vivoDown(VivoReadException e) {
        log.warn("wizard: VIVO read failed: {} {}", e.errorClass(), e.getMessage());
        return page(HttpStatus.BAD_GATEWAY, "VIVO did not answer",
                "We could not read this publication from VIVO. Please try again in a few minutes.");
    }

    @ExceptionHandler(VivoNotConfiguredException.class)
    ModelAndView vivoOff() {
        return page(HttpStatus.SERVICE_UNAVAILABLE, "Deposits from VIVO are not available",
                "This service is not connected to VIVO yet. Please contact the library.");
    }

    @ExceptionHandler(org.shareok.deposit.authz.NotAnAuthorException.class)
    ModelAndView notAnAuthor(org.shareok.deposit.authz.NotAnAuthorException e) {
        return page(HttpStatus.FORBIDDEN, "Only the publication's authors can deposit it", e.getMessage()
                + " If you are an author, ask for your email or ORCID iD to be added to your VIVO profile, or contact "
                + "the library, who can deposit it for you.");
    }

    @ExceptionHandler(org.shareok.deposit.service.CannotDepositException.class)
    ModelAndView cannotDeposit(org.shareok.deposit.service.CannotDepositException e) {
        return page(HttpStatus.FORBIDDEN, "You cannot deposit to " + repo() + " yet", e.getMessage());
    }

    @ExceptionHandler(org.shareok.deposit.service.TargetUnavailableException.class)
    ModelAndView repositoryDown(org.shareok.deposit.service.TargetUnavailableException e) {
        log.warn("wizard: repository unavailable: {}", e.getMessage());
        return page(HttpStatus.SERVICE_UNAVAILABLE, repo() + " did not answer",
                "We could not reach " + repo() + " just now. Your work is saved; please try again in a few minutes.");
    }

    // The three below are a safety net: pages that expect these catch them and answer in place.
    // Whatever else lets one through still gets a plain page, never the server's generic error.

    @ExceptionHandler(org.shareok.deposit.service.TargetPausedException.class)
    ModelAndView paused() {
        return page(HttpStatus.SERVICE_UNAVAILABLE, "Deposits to " + repo() + " are paused",
                "Library staff are fixing a problem with the connection to " + repo() + ". Nothing was changed and "
                        + "your work is saved; please try again later.");
    }

    @ExceptionHandler(org.shareok.deposit.target.DepositTargetException.class)
    ModelAndView repositoryRefused(org.shareok.deposit.target.DepositTargetException e) {
        log.warn("wizard: repository call failed: {} {}", e.errorClass(), e.getMessage());
        return page(HttpStatus.BAD_GATEWAY, repo() + " could not do that just now",
                "We could not complete this with " + repo() + ". Nothing was changed and your work is saved; please "
                        + "try again in a few minutes, or contact the library if it keeps happening.");
    }

    @ExceptionHandler(org.shareok.deposit.service.ConcurrentChangeException.class)
    ModelAndView changedMeanwhile() {
        return page(HttpStatus.CONFLICT, "This deposit changed while you were working on it",
                "It may be open in another tab, or already on its way. Go to My deposits to see where it is.");
    }

    @ExceptionHandler(IllegalTransitionException.class)
    ModelAndView tooLate() {
        return page(HttpStatus.CONFLICT, "This deposit can no longer be changed",
                "It has already been sent to library staff. Go to My deposits to see where it is.");
    }
}
