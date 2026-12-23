package org.shareok.deposit.web;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;
import org.shareok.deposit.api.ActorResolver;
import org.shareok.deposit.domain.IllegalTransitionException;
import org.shareok.deposit.service.ConcurrentChangeException;
import org.shareok.deposit.service.Deposit;
import org.shareok.deposit.service.OperatorService;
import org.shareok.deposit.service.TargetPausedException;
import org.shareok.deposit.target.TargetId;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The staff page (plan 11, "one dashboard of deposit states"): repository connections with pause
 * and resume, deposits by state, and what needs a person, with the actions that used to need SQL.
 * Staff only; others get a 403 page.
 */
@Controller
@RequestMapping("/deposit/staff")
public class StaffController {

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMM yyyy, h:mm a", Locale.ENGLISH);

    private final OperatorService ops;
    private final ActorResolver actors;

    public StaffController(OperatorService ops, ActorResolver actors) {
        this.ops = ops;
        this.actors = actors;
    }

    @GetMapping({"", "/"})
    public String overview(Authentication auth, Model model) {
        OperatorService.Overview o = ops.overview(actors.resolve(auth));
        model.addAttribute("overview", o);
        model.addAttribute("states", org.shareok.deposit.domain.DepositState.values());
        long h = Math.max(1, o.stuckAfter().toHours());
        model.addAttribute("stuckFor", h == 1 ? "an hour" : h + " hours");
        return "deposit/staff";
    }

    @PostMapping("/targets/{id}/pause")
    public String pause(@PathVariable String id, @RequestParam(defaultValue = "") String reason, Authentication auth,
                        RedirectAttributes flash) {
        if (reason.isBlank()) {
            flash.addFlashAttribute("pauseError", id);
            flash.addFlashAttribute("statusMessage", "Not paused: say why deposits are being paused.");
            return "redirect:/deposit/staff#target-" + id;
        }
        boolean started = ops.pause(new TargetId(id), reason, actors.resolve(auth));
        flash.addFlashAttribute("statusMessage", started ? "Deposits to " + id + " are paused."
                : id + " was already paused.");
        return "redirect:/deposit/staff";
    }

    @PostMapping("/targets/{id}/resume")
    public String resume(@PathVariable String id, Authentication auth, RedirectAttributes flash) {
        boolean was = ops.resume(new TargetId(id), actors.resolve(auth));
        flash.addFlashAttribute("statusMessage", was ? "Deposits to " + id + " are running again. Waiting retries "
                + "will be sent within a minute." : id + " was not paused.");
        return "redirect:/deposit/staff";
    }

    @PostMapping("/deposits/{id}/retry")
    public String retry(@PathVariable UUID id, @RequestParam(defaultValue = "staff") String back, Authentication auth,
                        RedirectAttributes flash) {
        String message;
        try {
            Deposit d = ops.retry(id, actors.resolve(auth));
            message = "“" + title(d) + "” was tried again: " + switch (d.state()) {
                case SUBMITTED -> "it is now with library staff for review.";
                case FAILED_RETRYABLE -> "it failed again and will be retried automatically.";
                case FAILED_PERMANENT -> "it failed again (" + d.lastErrorClass() + "). See its history.";
                default -> "it is now " + d.state() + ".";
            };
        } catch (TargetPausedException e) {
            message = "Not retried: deposits to that repository are paused. Resume it first.";
        } catch (IllegalTransitionException | ConcurrentChangeException e) {
            message = "Not retried: the deposit is no longer failed.";
        }
        flash.addFlashAttribute("statusMessage", message);
        return "status".equals(back) ? "redirect:/deposit/" + id : "redirect:/deposit/staff";
    }

    @PostMapping("/deposits/{id}/continue")
    public String continueSending(@PathVariable UUID id, Authentication auth, RedirectAttributes flash) {
        String message;
        try {
            Deposit d = ops.continueSending(id, actors.resolve(auth));
            message = "\u201C" + title(d) + "\u201D: " + switch (d.state()) {
                case SUBMITTED -> "sending finished; it is now with library staff for review.";
                case FAILED_RETRYABLE -> "sending failed again and will be retried automatically.";
                case FAILED_PERMANENT -> "sending failed (" + d.lastErrorClass() + "). See its history.";
                default -> "it is now " + d.state() + ".";
            };
        } catch (TargetPausedException e) {
            message = "Not continued: deposits to that repository are paused. Resume it first.";
        } catch (IllegalTransitionException | ConcurrentChangeException e) {
            message = "Not continued: " + e.getMessage() + ".";
        }
        flash.addFlashAttribute("statusMessage", message);
        return "redirect:/deposit/staff";
    }

    @PostMapping("/deposits/{id}/reopen")
    public String reopen(@PathVariable UUID id, Authentication auth, RedirectAttributes flash) {
        String message;
        try {
            Deposit d = ops.reopenRejected(id, actors.resolve(auth));
            message = "\u201C" + title(d) + "\u201D is no longer marked as returned: " + switch (d.state()) {
                case SUBMITTED -> "it is with library staff for review again.";
                case ARCHIVED, LINKED -> "it is published.";
                default -> "it is now " + d.state() + ".";
            } + " The depositor was told earlier that it was not published; let them know.";
        } catch (TargetPausedException e) {
            message = "Not changed: deposits to that repository are paused. Resume it first.";
        } catch (org.shareok.deposit.service.DuplicateDepositException e) {
            message = "Not changed: this publication or DOI has been deposited again since. Withdraw that deposit first.";
        } catch (org.shareok.deposit.target.DepositTargetException e) {
            message = "Not changed: the repository could not be asked about the item. Try again in a few minutes.";
        } catch (IllegalTransitionException | ConcurrentChangeException e) {
            message = "Not changed: " + e.getMessage() + ".";
        }
        flash.addFlashAttribute("statusMessage", message);
        return "redirect:/deposit/" + id;
    }

    /** For templates: a short local date and time. */
    public static String when(Instant i) {
        return i == null ? "" : WHEN.format(i.atZone(ZoneId.systemDefault()));
    }

    private static String title(Deposit d) {
        return d.record().title() == null ? "Untitled" : d.record().title();
    }
}
