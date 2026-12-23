package org.shareok.deposit.api;

import org.shareok.deposit.domain.IllegalTransitionException;
import org.shareok.deposit.files.RejectedFileException;
import org.shareok.deposit.service.ConcurrentChangeException;
import org.shareok.deposit.service.DuplicateDepositException;
import org.shareok.deposit.service.NotAllowedException;
import org.shareok.deposit.service.TargetPausedException;
import org.shareok.deposit.service.ValidationFailedException;
import org.shareok.deposit.target.DepositTargetException;
import org.shareok.deposit.vivo.PublicationNotFoundException;
import org.shareok.deposit.vivo.VivoNotConfiguredException;
import org.shareok.deposit.vivo.VivoReadException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

/** Problem details for the REST API only; the wizard's pages have their own handler. */
@RestControllerAdvice(basePackageClasses = DepositController.class)
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(PublicationNotFoundException.class)
    ProblemDetail notInVivo(PublicationNotFoundException e) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "Publication not found in VIVO", e.getMessage());
    }

    @ExceptionHandler(VivoReadException.class)
    ProblemDetail vivoDown(VivoReadException e) {
        log.warn("VIVO read failed: {} {}", e.errorClass(), e.getMessage());
        return problem(HttpStatus.BAD_GATEWAY, "VIVO did not answer",
                "The publication's details could not be read from VIVO. Please try again later.");
    }

    @ExceptionHandler(VivoNotConfiguredException.class)
    ProblemDetail vivoOff(VivoNotConfiguredException e) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "VIVO is not connected", e.getMessage());
    }

    @ExceptionHandler(ValidationFailedException.class)
    ProblemDetail validation(ValidationFailedException e) {
        ProblemDetail p = problem(HttpStatus.UNPROCESSABLE_ENTITY, "Some details need attention", e.getMessage());
        p.setProperty("problems", e.problems());
        return p;
    }

    @ExceptionHandler(org.shareok.deposit.authz.NotAnAuthorException.class)
    ProblemDetail notAnAuthor(org.shareok.deposit.authz.NotAnAuthorException e) {
        return problem(HttpStatus.FORBIDDEN, "Not an author", e.getMessage());
    }

    @ExceptionHandler(org.shareok.deposit.service.CannotDepositException.class)
    ProblemDetail cannotDeposit(org.shareok.deposit.service.CannotDepositException e) {
        return problem(HttpStatus.FORBIDDEN, "Cannot deposit", e.getMessage());
    }

    @ExceptionHandler(DuplicateDepositException.class)
    ProblemDetail duplicate(DuplicateDepositException e) {
        ProblemDetail p = problem(HttpStatus.CONFLICT, "Already deposited", e.getMessage());
        if (!e.existing().isEmpty()) {
            p.setProperty("existing", e.existing());
        }
        return p;
    }

    @ExceptionHandler(org.shareok.deposit.service.TargetUnavailableException.class)
    ProblemDetail unavailable(org.shareok.deposit.service.TargetUnavailableException e) {
        log.warn("submit blocked: {}", e.getMessage());
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Please try again shortly",
                "The repository could not be checked for an existing copy of this work, so nothing was sent. "
                        + "Your deposit is saved.");
    }

    @ExceptionHandler({IllegalTransitionException.class, ConcurrentChangeException.class})
    ProblemDetail conflict(RuntimeException e) {
        return problem(HttpStatus.CONFLICT, "Not possible right now", e.getMessage());
    }

    @ExceptionHandler(NotAllowedException.class)
    ProblemDetail notFound(NotAllowedException e) {
        return problem(HttpStatus.NOT_FOUND, "Not found", e.getMessage());
    }

    @ExceptionHandler(org.shareok.deposit.service.NotStaffException.class)
    ProblemDetail notStaff(org.shareok.deposit.service.NotStaffException e) {
        return problem(HttpStatus.FORBIDDEN, "Library staff only", e.getMessage());
    }

    @ExceptionHandler(TargetPausedException.class)
    ProblemDetail paused(TargetPausedException e) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Deposits are paused",
                "Deposits to this repository are paused while staff fix a problem. Your draft is saved.");
    }

    @ExceptionHandler(RejectedFileException.class)
    ProblemDetail rejectedFile(RejectedFileException e) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "File not accepted", e.getMessage());
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ProblemDetail tooLarge(MaxUploadSizeExceededException e) {
        return problem(HttpStatus.PAYLOAD_TOO_LARGE, "File too large", "The file is larger than the upload limit.");
    }

    @ExceptionHandler(DepositTargetException.class)
    ProblemDetail target(DepositTargetException e) {
        return problem(HttpStatus.BAD_GATEWAY, "The repository did not accept the request", e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail badRequest(IllegalArgumentException e) {
        return problem(HttpStatus.BAD_REQUEST, "Bad request", e.getMessage());
    }

    private static ProblemDetail problem(HttpStatus status, String title, String detail) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(status, detail);
        p.setTitle(title);
        return p;
    }

}
