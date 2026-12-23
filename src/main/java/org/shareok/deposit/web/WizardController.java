package org.shareok.deposit.web;

import java.io.IOException;
import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.shareok.deposit.DepositProperties;
import org.shareok.deposit.api.ActorResolver;
import org.shareok.deposit.domain.DepositState;
import org.shareok.deposit.domain.Doi;
import org.shareok.deposit.domain.IllegalTransitionException;
import org.shareok.deposit.domain.PublicationRecord;
import org.shareok.deposit.domain.PublicationRecord.Contributor;
import org.shareok.deposit.files.RejectedFileException;
import org.shareok.deposit.service.Actor;
import org.shareok.deposit.service.Deposit;
import org.shareok.deposit.service.DepositFile;
import org.shareok.deposit.service.DepositService;
import org.shareok.deposit.service.DepositService.DraftInput;
import org.shareok.deposit.service.DepositValidator;
import org.shareok.deposit.service.DuplicateDepositException;
import org.shareok.deposit.service.TargetPausedException;
import org.shareok.deposit.service.TargetUnavailableException;
import org.shareok.deposit.service.ValidationFailedException;
import org.shareok.deposit.target.TargetId;
import org.shareok.deposit.target.TargetRegistry;
import org.shareok.deposit.vivo.VivoPublication;
import org.shareok.deposit.vivo.VivoPublicationReader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The deposit wizard: server-rendered pages that work without JavaScript, one task
 * per step, each saved server-side as soon as it is posted, even when it has errors, so a timeout or
 * mistake never loses work.
 *
 * <p>Starting a deposit is GET (shows what VIVO holds) then POST (creates the draft), so a link from
 * VIVO or anywhere else can never create drafts on a user's behalf.
 */
@Controller
@RequestMapping("/deposit")
public class WizardController {

    private static final Pattern DATE = Pattern.compile("\\d{4}(-(0[1-9]|1[0-2])(-(0[1-9]|[12]\\d|3[01]))?)?");
    private static final Pattern ORCID = Pattern.compile("\\d{4}-\\d{4}-\\d{4}-\\d{3}[\\dX]");
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMMM yyyy 'at' h:mm a", Locale.ENGLISH);

    private final DepositService service;
    private final VivoPublicationReader vivo;
    private final TargetRegistry targets;
    private final ActorResolver actors;
    private final DepositProperties props;
    private final CurrentRepository repository;
    private final org.shareok.deposit.service.OperatorService ops;

    public WizardController(DepositService service, VivoPublicationReader vivo, TargetRegistry targets,
                            ActorResolver actors, DepositProperties props, CurrentRepository repository,
                            org.shareok.deposit.service.OperatorService ops) {
        this.ops = ops;
        this.service = service;
        this.vivo = vivo;
        this.targets = targets;
        this.actors = actors;
        this.props = props;
        this.repository = repository;
    }

    /** Wizard pages: the steps and retention period (help link, session and header: {@link PageModel}). */
    @ModelAttribute
    void common(Model model) {
        model.addAttribute("steps", WizardStep.values());
        model.addAttribute("retentionDays", Math.max(1, props.stagingRetention().toDays()));
    }

    // ------------------------------------------------------------------ my deposits, help

    private static final java.util.Set<DepositState> NEEDS_ATTENTION =
            java.util.EnumSet.of(DepositState.DRAFT, DepositState.VALIDATED, DepositState.REJECTED);
    private static final java.util.Set<DepositState> FINISHED =
            java.util.EnumSet.of(DepositState.ARCHIVED, DepositState.LINKED, DepositState.WITHDRAWN);

    /** "My deposits", grouped: needs your attention, with library staff, finished (folded away). */
    @GetMapping({"", "/"})
    public String list(Authentication auth, Model model) {
        Actor actor = actors.resolve(auth);
        List<Deposit> visible = service.mine(actor, false);
        model.addAttribute("attention", visible.stream().filter(d -> NEEDS_ATTENTION.contains(d.state())).toList());
        model.addAttribute("withStaff", visible.stream()
                .filter(d -> !NEEDS_ATTENTION.contains(d.state()) && !FINISHED.contains(d.state())).toList());
        model.addAttribute("finished", visible.stream().filter(d -> FINISHED.contains(d.state())).toList());
        model.addAttribute("hiddenCount", service.mine(actor, true).size());
        return "deposit/list";
    }

    @GetMapping("/hidden")
    public String hidden(Authentication auth, Model model) {
        model.addAttribute("deposits", service.mine(actors.resolve(auth), true));
        return "deposit/hidden";
    }

    /** "Remove from my deposits": hides a finished deposit; never deletes it. Undo: restore. */
    @PostMapping("/{id}/hide")
    public String hide(@PathVariable UUID id, Authentication auth, Model model, RedirectAttributes flash) {
        try {
            Deposit d = service.hide(id, actors.resolve(auth));
            flash.addFlashAttribute("statusMessage", "\u201C" + titleOf(d) + "\u201D was removed from your list. "
                    + "You can bring it back from Hidden deposits.");
            return "redirect:/deposit";
        } catch (IllegalTransitionException e) {
            model.addAttribute("existingItems", List.of());
            return problem(model, "This deposit stays on your list",
                    "Deposits that are still in progress or with library staff stay on your list, so you can follow "
                            + "them. You can remove it once it is finished.");
        }
    }

    @PostMapping("/{id}/restore")
    public String restore(@PathVariable UUID id, Authentication auth, RedirectAttributes flash) {
        Deposit d = service.restoreToList(id, actors.resolve(auth));
        flash.addFlashAttribute("statusMessage", "\u201C" + titleOf(d) + "\u201D is back on your list.");
        return "redirect:/deposit";
    }

    private static String titleOf(Deposit d) {
        return d.record().title() == null ? "Untitled" : d.record().title();
    }

    /** For templates: whether a deposit may be removed from the list. */
    public static boolean hideable(DepositState s) {
        return DepositState.HIDEABLE.contains(s);
    }

    @GetMapping("/help")
    public String help() {
        return "deposit/help";
    }

    /** Keeps the session alive (the timeout warning's "Stay signed in" button). */
    @PostMapping("/keepalive")
    public ResponseEntity<Void> keepalive() {
        return ResponseEntity.noContent().build();
    }

    // ------------------------------------------------------------------ start (from the VIVO button)

    @GetMapping("/start")
    public String start(@RequestParam("publication") String publicationUri, Authentication auth, Model model) {
        Actor actor = actors.resolve(auth);
        String uri = vivo.validate(publicationUri).toString();
        Optional<Deposit> existing = service.activeDepositOf(target(auth), uri);
        if (existing.isPresent()) {
            if (existing.get().depositorId().equals(actor.id())) {
                model.addAttribute("existing", existing.get());
                return "deposit/start";
            }
            return problem(model, "This publication is already being deposited",
                    "Someone else has already started depositing this publication to " + repoName(auth) + ". "
                            + "Contact the library if you think this is a mistake.");
        }
        VivoPublication pub = vivo.read(uri);
        model.addAttribute("basis", service.authorize(actor, pub)); // not an author: the problem page
        model.addAttribute("publication", pub.record());
        model.addAttribute("publicationUri", uri);
        model.addAttribute("depositor", service.resolveDepositor(target(auth), actor));
        return "deposit/start";
    }

    @PostMapping("/start")
    public String create(@RequestParam("publication") String publicationUri, Authentication auth, Model model) {
        Actor actor = actors.resolve(auth);
        try {
            Deposit d = service.createFromVivo(target(auth), publicationUri, false, false, actor);
            return "redirect:/deposit/" + d.id() + "/" + WizardStep.DETAILS.path();
        } catch (DuplicateDepositException e) {
            Optional<Deposit> mine = service.activeDepositOf(target(auth), vivo.validate(publicationUri).toString())
                    .filter(d -> d.depositorId().equals(actor.id()));
            if (mine.isPresent()) {
                return "redirect:/deposit/" + mine.get().id() + "/" + WizardStep.DETAILS.path();
            }
            model.addAttribute("existingItems", e.existing());
            return problem(model, "This work is already in " + repoName(auth), e.getMessage());
        }
    }

    // ------------------------------------------------------------------ step 1: details

    @GetMapping("/{id}/details")
    public String details(@PathVariable UUID id, Authentication auth, Model model) {
        Deposit d = editable(id, auth);
        if (d == null) {
            return "redirect:/deposit/" + id;
        }
        PublicationRecord r = d.record();
        return detailsPage(model, d, new DetailsForm(nz(r.title()), nz(r.issued()), nz(r.doi()), nz(r.venue()),
                nz(r.abstractText()), String.join("\n", r.subjects()), nz(r.volume()), nz(r.issue()), nz(r.pageStart()),
                nz(r.pageEnd())), new FormErrors());
    }

    @PostMapping("/{id}/details")
    public String saveDetails(@PathVariable UUID id, @RequestParam(defaultValue = "") String title,
                              @RequestParam(defaultValue = "") String issued, @RequestParam(defaultValue = "") String doi,
                              @RequestParam(defaultValue = "") String venue,
                              @RequestParam(defaultValue = "") String abstractText,
                              @RequestParam(defaultValue = "") String subjects,
                              @RequestParam(defaultValue = "") String volume, @RequestParam(defaultValue = "") String issue,
                              @RequestParam(defaultValue = "") String pageStart,
                              @RequestParam(defaultValue = "") String pageEnd,
                              @RequestParam(defaultValue = "") String collection, Authentication auth, Model model) {
        Deposit d = editable(id, auth);
        if (d == null) {
            return "redirect:/deposit/" + id;
        }
        FormErrors errors = new FormErrors();
        if (!collection.isBlank() && !collection.equals(d.collectionIri().toString())) {
            try {
                d = service.chooseCollection(id, java.net.URI.create(collection), actors.resolve(auth));
            } catch (IllegalArgumentException e) {
                errors.add("collection-1", "Choose one of the listed collections");
            }
        }
        if (title.isBlank()) {
            errors.add("title", "Enter the title of the publication");
        }
        if (issued.isBlank()) {
            errors.add("issued", "Enter the date of publication");
        } else if (!DATE.matcher(issued.strip()).matches()) {
            errors.add("issued", "Date of publication must be a year, year and month, or full date, like 2026-03");
        }
        if (!doi.isBlank() && Doi.bare(doi) == null) {
            errors.add("doi", "Enter the DOI in the format 10.1234/abcd, or leave it blank");
        }
        List<String> keywords = new ArrayList<>(new LinkedHashSet<>(subjects.lines().map(String::strip)
                .filter(s -> !s.isEmpty()).toList()));
        PublicationRecord updated = d.record().withDetails(blankToNull(title), blankToNull(doi), blankToNull(issued),
                blankToNull(abstractText), blankToNull(venue), keywords, blankToNull(volume), blankToNull(issue),
                blankToNull(pageStart), blankToNull(pageEnd));
        try {
            save(d, updated, d.rightsAttested(), auth);
        } catch (DuplicateDepositException e) {
            errors.add("doi", e.existing().isEmpty() ? "Another deposit already uses this DOI"
                    : duplicateText(e.existing().get(0), repoName(auth)));
        }
        if (errors.any()) {
            return detailsPage(model, d, new DetailsForm(title, issued, doi, venue, abstractText, subjects, volume, issue,
                    pageStart, pageEnd), errors);
        }
        return next(id, WizardStep.DETAILS);
    }

    private String detailsPage(Model model, Deposit d, DetailsForm form, FormErrors errors) {
        model.addAttribute("collections", service.collectionsFor(d));
        model.addAttribute("deposit", d);
        model.addAttribute("step", WizardStep.DETAILS);
        model.addAttribute("errors", errors);
        model.addAttribute("form", form);
        return "deposit/details";
    }

    /** Values as entered, re-shown on the page (also after errors). */
    public record DetailsForm(String title, String issued, String doi, String venue, String abstractText,
                              String subjects, String volume, String issue, String pageStart, String pageEnd) {
    }

    // ------------------------------------------------------------------ step 2: authors

    /** One row of the authors form. */
    public record AuthorRow(String family, String given, String orcid) {
        boolean blank() {
            return family.isBlank() && given.isBlank() && orcid.isBlank();
        }
    }

    @GetMapping("/{id}/authors")
    @SuppressWarnings("unchecked")
    public String authors(@PathVariable UUID id, Authentication auth, Model model) {
        Deposit d = editable(id, auth);
        if (d == null) {
            return "redirect:/deposit/" + id;
        }
        // After add/move/remove the rows on screen (blank ones included) arrive as a flash attribute.
        List<AuthorRow> rows = model.containsAttribute("authorRows") ? (List<AuthorRow>) model.getAttribute("authorRows")
                : d.record().contributors().stream()
                        .map(c -> new AuthorRow(nz(c.familyName()), nz(c.givenName()), nz(c.orcid()))).toList();
        return authorsPage(model, d, rows.isEmpty() ? List.of(new AuthorRow("", "", "")) : rows, new FormErrors());
    }

    /**
     * Saves the rows, then applies {@code action}: {@code save} (validate and continue), {@code add},
     * {@code up-N}, {@code down-N} or {@code remove-N}. Reordering uses buttons, never dragging
     * (SC 2.5.7). After a move the page reloads at the moved author ({@code #author-N}).
     */
    @PostMapping("/{id}/authors")
    public String saveAuthors(@PathVariable UUID id, @RequestParam(name = "family", required = false) List<String> family,
                              @RequestParam(name = "given", required = false) List<String> given,
                              @RequestParam(name = "orcid", required = false) List<String> orcid,
                              @RequestParam(defaultValue = "save") String action, Authentication auth, Model model,
                              RedirectAttributes flash) {
        Deposit d = editable(id, auth);
        if (d == null) {
            return "redirect:/deposit/" + id;
        }
        List<AuthorRow> rows = new ArrayList<>();
        int n = family == null ? 0 : family.size();
        for (int i = 0; i < n; i++) {
            rows.add(new AuthorRow(family.get(i).strip(), at(given, i).strip(), normalizeOrcid(at(orcid, i))));
        }
        int focus = -1;
        if (action.equals("add")) {
            rows.add(new AuthorRow("", "", ""));
            focus = rows.size() - 1;
        } else if (action.startsWith("up-") || action.startsWith("down-") || action.startsWith("remove-")) {
            int i = Integer.parseInt(action.substring(action.indexOf('-') + 1));
            if (i >= 0 && i < rows.size()) {
                if (action.startsWith("up-") && i > 0) {
                    rows.add(i - 1, rows.remove(i));
                    focus = i - 1;
                } else if (action.startsWith("down-") && i + 1 < rows.size()) {
                    rows.add(i + 1, rows.remove(i));
                    focus = i + 1;
                } else if (action.startsWith("remove-")) {
                    rows.remove(i);
                    focus = Math.max(0, i - 1);
                }
            }
        }
        if (action.equals("save")) {
            rows.removeIf(AuthorRow::blank);
        }
        saveContributors(d, rows, auth);
        if (!action.equals("save")) {
            flash.addFlashAttribute("authorRows", rows);
            return "redirect:/deposit/" + id + "/authors" + (focus >= 0 && !rows.isEmpty() ? "#author-" + (focus + 1) : "");
        }
        FormErrors errors = new FormErrors();
        if (rows.isEmpty()) {
            errors.add("family-1", "Add at least one author");
        }
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).family().isBlank()) {
                errors.add("family-" + (i + 1), "Enter the family name of author " + (i + 1));
            }
            if (!rows.get(i).orcid().isBlank() && !ORCID.matcher(rows.get(i).orcid()).matches()) {
                errors.add("orcid-" + (i + 1), "ORCID iD of author " + (i + 1) + " must look like 0000-0002-1825-0097");
            }
        }
        if (errors.any()) {
            return authorsPage(model, d, rows.isEmpty() ? List.of(new AuthorRow("", "", "")) : rows, errors);
        }
        return next(id, WizardStep.AUTHORS);
    }

    private void saveContributors(Deposit d, List<AuthorRow> rows, Authentication auth) {
        List<Contributor> cs = rows.stream().filter(row -> !row.blank())
                .map(row -> new Contributor(row.family(), blankToNull(row.given()), blankToNull(row.orcid()))).toList();
        // Blank rows are kept on screen only; the stored record holds real authors.
        PublicationRecord updated = d.record().withContributors(cs);
        save(d, updated, d.rightsAttested(), auth);
    }

    private String authorsPage(Model model, Deposit d, List<AuthorRow> rows, FormErrors errors) {
        model.addAttribute("deposit", d);
        model.addAttribute("step", WizardStep.AUTHORS);
        model.addAttribute("errors", errors);
        model.addAttribute("authors", rows);
        return "deposit/authors";
    }

    // ------------------------------------------------------------------ step 3: files

    @GetMapping("/{id}/files")
    public String files(@PathVariable UUID id, Authentication auth, Model model) {
        Deposit d = editable(id, auth);
        if (d == null) {
            return "redirect:/deposit/" + id;
        }
        return filesPage(model, d, auth, new FormErrors());
    }

    @PostMapping("/{id}/files")
    public String upload(@PathVariable UUID id, @RequestParam(name = "file", required = false) MultipartFile file,
                         Authentication auth, Model model, RedirectAttributes flash) throws IOException {
        Deposit d = editable(id, auth);
        if (d == null) {
            return "redirect:/deposit/" + id;
        }
        FormErrors errors = new FormErrors();
        if (file == null || file.isEmpty()) {
            errors.add("file", "Choose a file to upload");
            return filesPage(model, d, auth, errors);
        }
        try {
            DepositFile f = service.addFile(id, file.getOriginalFilename(), file.getInputStream(), actors.resolve(auth));
            flash.addFlashAttribute("statusMessage", f.filename() + " uploaded.");
        } catch (RejectedFileException e) {
            errors.add("file", e.getMessage());
            return filesPage(model, d, auth, errors);
        } catch (IllegalArgumentException e) {
            errors.add("file", e.getMessage());
            return filesPage(model, d, auth, errors);
        }
        return "redirect:/deposit/" + id + "/files";
    }

    @PostMapping("/{id}/files/{fileId}/remove")
    public String removeFile(@PathVariable UUID id, @PathVariable UUID fileId, Authentication auth,
                             RedirectAttributes flash) throws IOException {
        Deposit d = editable(id, auth);
        if (d == null) {
            return "redirect:/deposit/" + id;
        }
        String name = service.files(id, actors.resolve(auth)).stream().filter(f -> f.id().equals(fileId))
                .map(DepositFile::filename).findFirst().orElse("The file");
        service.removeFile(id, fileId, actors.resolve(auth));
        flash.addFlashAttribute("statusMessage", name + " removed.");
        return "redirect:/deposit/" + id + "/files";
    }

    /**
     * Continue from Files. With no files, {@code metadataOnly} must be ticked, and the repository's
     * profile must accept deposits of the details only.
     */
    @PostMapping("/{id}/files/continue")
    public String filesContinue(@PathVariable UUID id, @RequestParam(defaultValue = "false") boolean metadataOnly,
                                Authentication auth, Model model) {
        Deposit d = editable(id, auth);
        if (d == null) {
            return "redirect:/deposit/" + id;
        }
        boolean noFiles = service.files(id, actors.resolve(auth)).isEmpty();
        boolean wanted = noFiles && metadataOnly && repository.profile(auth).metadataOnly();
        if (wanted != d.metadataOnly()) {
            service.updateDraft(id, new DraftInput(d.targetId(), d.record(), d.rightsAttested(), wanted),
                    actors.resolve(auth));
        }
        if (noFiles && !metadataOnly) {
            return filesPage(model, service.get(id, actors.resolve(auth)), auth, new FormErrors()
                    .add("file", repository.profile(auth).metadataOnly()
                            ? "Upload at least one file, or tick \u201CThis deposit has no files\u201D"
                            : "Upload at least one file"));
        }
        return next(id, WizardStep.FILES);
    }

    private String filesPage(Model model, Deposit d, Authentication auth, FormErrors errors) {
        model.addAttribute("deposit", d);
        model.addAttribute("step", WizardStep.FILES);
        model.addAttribute("errors", errors);
        model.addAttribute("files", service.files(d.id(), actors.resolve(auth)));
        model.addAttribute("maxFileSizeMb", targets.profile(d.targetId()).map(p -> p.maxFileSizeMb()).orElse(0L));
        model.addAttribute("uploadLimits", service.uploadLimits());
        return "deposit/files";
    }

    // ------------------------------------------------------------------ step 4: rights

    @GetMapping("/{id}/rights")
    public String rights(@PathVariable UUID id, Authentication auth, Model model) {
        Deposit d = editable(id, auth);
        if (d == null) {
            return "redirect:/deposit/" + id;
        }
        String chosen = Licence.byLabel(nz(d.record().rights())).map(Licence::id).orElse("");
        return rightsPage(model, d, chosen, d.rightsAttested(), new FormErrors());
    }

    @PostMapping("/{id}/rights")
    public String saveRights(@PathVariable UUID id, @RequestParam(defaultValue = "") String licence,
                             @RequestParam(defaultValue = "false") boolean rightsAttested, Authentication auth,
                             Model model) {
        Deposit d = editable(id, auth);
        if (d == null) {
            return "redirect:/deposit/" + id;
        }
        Optional<Licence> l = Licence.byId(licence);
        PublicationRecord updated = d.record().withRights(l.map(Licence::label).orElse(null),
                l.map(Licence::uri).orElse(null));
        save(d, updated, rightsAttested, auth);
        FormErrors errors = new FormErrors();
        if (l.isEmpty()) {
            errors.add("licence-" + Licence.OPTIONS.get(0).id(), "Choose a licence");
        }
        if (!rightsAttested) {
            errors.add("rightsAttested", "Confirm that you have the right to deposit this work");
        }
        if (errors.any()) {
            return rightsPage(model, d, licence, rightsAttested, errors);
        }
        return next(id, WizardStep.RIGHTS);
    }

    private String rightsPage(Model model, Deposit d, String chosen, boolean attested, FormErrors errors) {
        model.addAttribute("deposit", d);
        model.addAttribute("step", WizardStep.RIGHTS);
        model.addAttribute("errors", errors);
        model.addAttribute("licences", Licence.OPTIONS);
        model.addAttribute("chosenLicence", chosen);
        model.addAttribute("attested", attested);
        return "deposit/rights";
    }

    // ------------------------------------------------------------------ step 5: review and submit

    @GetMapping("/{id}/review")
    public String review(@PathVariable UUID id, Authentication auth, Model model) {
        Deposit d = editable(id, auth);
        if (d == null) {
            return "redirect:/deposit/" + id;
        }
        return reviewPage(model, d, auth, problemsToFix(d, auth), false);
    }

    @PostMapping("/{id}/submit")
    public String submit(@PathVariable UUID id, Authentication auth, Model model) {
        Deposit d = editable(id, auth);
        if (d == null) {
            return "redirect:/deposit/" + id;
        }
        FormErrors errors = problemsToFix(d, auth);
        if (!errors.any()) {
            try {
                service.submit(id, actors.resolve(auth));
                return "redirect:/deposit/" + id;
            } catch (ValidationFailedException e) {
                e.problems().forEach(p -> errors.addLink(p.field(), p.message(), stepHref(id, p.field())));
            } catch (DuplicateDepositException e) {
                errors.addLink("duplicate", e.existing().isEmpty() ? e.getMessage()
                        : duplicateText(e.existing().get(0), repoName(auth)),
                        "/deposit/" + id + "/details#doi");
            } catch (org.shareok.deposit.service.ConcurrentChangeException e) {
                // a second click, or another tab: it is already being sent; show where it is
                return "redirect:/deposit/" + id;
            } catch (TargetUnavailableException | TargetPausedException e) {
                errors.addLink("unavailable", repoName(auth) + " could not be reached, so nothing was sent. Your deposit is "
                        + "saved; please try again in a few minutes.", "#submit");
            }
        }
        return reviewPage(model, service.get(id, actors.resolve(auth)), auth, errors, true);
    }

    /** Everything that must be fixed before submitting, each linking to the step that fixes it. */
    private FormErrors problemsToFix(Deposit d, Authentication auth) {
        FormErrors errors = new FormErrors();
        List<DepositFile> files = service.files(d.id(), actors.resolve(auth));
        for (DepositValidator.Problem p : DepositValidator.validate(d, files,
                targets.profile(d.targetId()).map(org.shareok.deposit.target.TargetProfile::metadataOnly).orElse(false))) {
            errors.addLink(p.field() + p.message(), p.message(), stepHref(d.id(), p.field()));
        }
        if (Licence.byLabel(nz(d.record().rights())).isEmpty()) {
            errors.addLink("licence", "Choose a licence", "/deposit/" + d.id() + "/rights");
        }
        return errors;
    }

    private static String stepHref(UUID id, String field) {
        WizardStep step = field.startsWith("contributors") ? WizardStep.AUTHORS
                : field.equals("files") ? WizardStep.FILES
                : field.equals("rightsAttested") || field.equals("licence") ? WizardStep.RIGHTS
                : WizardStep.DETAILS;
        return "/deposit/" + id + "/" + step.path();
    }

    private String reviewPage(Model model, Deposit d, Authentication auth, FormErrors errors, boolean afterSubmit) {
        model.addAttribute("collectionTitle", service.collectionsFor(d).stream()
                .filter(c -> c.iri().equals(d.collectionIri())).map(c -> c.title()).findFirst()
                .orElse(d.collectionIri().toString()));
        model.addAttribute("deposit", d);
        model.addAttribute("step", WizardStep.REVIEW);
        model.addAttribute("errors", errors);
        model.addAttribute("afterSubmit", afterSubmit);
        model.addAttribute("files", service.files(d.id(), actors.resolve(auth)));
        return "deposit/review";
    }

    // ------------------------------------------------------------------ status and withdraw

    @GetMapping("/{id}")
    public String status(@PathVariable UUID id, Authentication auth, Model model) {
        Actor actor = actors.resolve(auth);
        Deposit d = service.get(id, actor);
        if (actor.staff()) {
            // staff see who deposited it, its last error and its full audit trail, and may retry it
            model.addAttribute("history", ops.history(id, actor));
        }
        model.addAttribute("deposit", d);
        model.addAttribute("files", service.files(id, actors.resolve(auth)));
        model.addAttribute("nextAttempt", d.nextAttemptAt() == null ? null
                : WHEN.format(d.nextAttemptAt().atZone(ZoneId.systemDefault())));
        model.addAttribute("itemUrl", d.remoteIdentifier() == null ? null : targets.profile(d.targetId())
                .map(p -> p.itemUrlBase() + d.remoteIdentifier()).orElse(null));
        return "deposit/status";
    }

    @GetMapping("/{id}/withdraw")
    public String confirmWithdraw(@PathVariable UUID id, Authentication auth, Model model) {
        Deposit d = service.get(id, actors.resolve(auth));
        if (!d.state().isWithdrawable()) {
            return "redirect:/deposit/" + id;
        }
        model.addAttribute("deposit", d);
        return "deposit/withdraw";
    }

    @PostMapping("/{id}/withdraw")
    public String withdraw(@PathVariable UUID id, Authentication auth, RedirectAttributes flash) {
        try {
            service.withdraw(id, actors.resolve(auth));
            flash.addFlashAttribute("statusMessage", "Your deposit has been withdrawn.");
        } catch (IllegalTransitionException e) {
            flash.addFlashAttribute("statusMessage", "This deposit can no longer be withdrawn: library staff "
                    + "already have it.");
        } catch (TargetPausedException | org.shareok.deposit.target.DepositTargetException e) {
            // Withdrawing removes the unfinished item from the repository first; if that cannot be
            // done now, nothing is changed here either, so the two never disagree.
            flash.addFlashAttribute("statusMessage", "Your deposit was not withdrawn: " + repoName(auth)
                    + " could not be reached just now. Nothing has changed. Please try again in a few minutes.");
        } catch (org.shareok.deposit.service.ConcurrentChangeException e) {
            flash.addFlashAttribute("statusMessage", "Your deposit was not withdrawn: it changed while you were "
                    + "looking at it. Check where it is now, then try again if you still want to.");
        }
        return "redirect:/deposit/" + id;
    }

    // ------------------------------------------------------------------ helpers

    /** The deposit if the user may still edit it; null means "show the status page instead". */
    private Deposit editable(UUID id, Authentication auth) {
        Deposit d = service.get(id, actors.resolve(auth));
        return d.state().isEditable() ? d : null;
    }

    private void save(Deposit d, PublicationRecord record, boolean attested, Authentication auth) {
        service.updateDraft(d.id(), new DraftInput(d.targetId(), record, attested, d.metadataOnly()),
                actors.resolve(auth));
    }

    private static String next(UUID id, WizardStep step) {
        return "redirect:/deposit/" + id + "/" + WizardStep.values()[step.ordinal() + 1].path();
    }

    /** Why a DOI is refused, for each kind of existing item. */
    static String duplicateText(org.shareok.deposit.target.DoiLookup.ExistingItem e, String repo) {
        String title = e.title() == null || e.title().isBlank() ? "" : " (\u201C" + e.title() + "\u201D)";
        if (e.url() != null) {
            return "A work with this DOI is already in " + repo + ": " + e.url();
        }
        return switch (e.state() == null ? org.shareok.deposit.target.DepositStatus.RemoteState.UNKNOWN : e.state()) {
            case IN_REVIEW -> "You already have a deposit with this DOI in " + repo + title
                    + ", and library staff are reviewing it";
            case IN_PROGRESS -> "You already started a deposit with this DOI in " + repo + title
                    + ". Finish or remove it there instead";
            default -> "You already have an item with this DOI in " + repo + title;
        };
    }

    /** The repository the person signed in to (see {@link CurrentRepository}). */
    private TargetId target(Authentication auth) {
        return repository.id(auth);
    }

    private String repoName(Authentication auth) {
        return repository.profile(auth).name();
    }

    static String problem(Model model, String heading, String message) {
        model.addAttribute("problemHeading", heading);
        model.addAttribute("problemMessage", message);
        return "deposit/problem";
    }

    private static String normalizeOrcid(String v) {
        String s = v == null ? "" : v.strip();
        return s.replaceFirst("(?i)^https?://(www\\.)?orcid\\.org/", "");
    }

    private static String at(List<String> list, int i) {
        return list != null && i < list.size() && list.get(i) != null ? list.get(i) : "";
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** For templates: a date as "11 August 2026" in the server's time zone. */
    public static String date(java.time.Instant i) {
        return i == null ? "" : DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH)
                .format(i.atZone(ZoneId.systemDefault()));
    }

    /** For templates: a deposit state in plain language. */
    public static String stateText(DepositState s, String repo) {
        return switch (s) {
            case DRAFT, VALIDATED -> "Draft";
            case ENTRY_CREATED, FILES_SENT -> "Sending to " + repo;
            case SUBMITTED -> "With library staff for review";
            case ARCHIVED, LINKED -> "Published in " + repo;
            case FAILED_RETRYABLE -> "Delayed: we will try again";
            case FAILED_PERMANENT -> "Needs attention from library staff";
            case REJECTED -> "Returned by library staff";
            case WITHDRAWN -> "Withdrawn";
        };
    }
}
