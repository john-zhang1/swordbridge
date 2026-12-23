package org.shareok.deposit.service;

import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.shareok.deposit.DepositProperties;
import org.shareok.deposit.crosswalk.MetadataCrosswalk;
import org.shareok.deposit.crosswalk.YamlCrosswalk;
import org.shareok.deposit.domain.DepositState;
import org.shareok.deposit.domain.Doi;
import org.shareok.deposit.domain.IllegalTransitionException;
import org.shareok.deposit.domain.PublicationRecord;
import org.shareok.deposit.files.FileStaging;
import org.shareok.deposit.files.RejectedFileException;
import org.shareok.deposit.target.DepositHandle;
import org.shareok.deposit.target.DepositRecovery;
import org.shareok.deposit.target.DepositRequest;
import org.shareok.deposit.target.DepositStatus;
import org.shareok.deposit.target.DepositStatus.RemoteState;
import org.shareok.deposit.target.DepositTarget;
import org.shareok.deposit.target.DepositTargetException;
import org.shareok.deposit.target.DoiLookup;
import org.shareok.deposit.target.ErrorClass;
import org.shareok.deposit.target.StagedFile;
import org.shareok.deposit.target.TargetId;
import org.shareok.deposit.target.TargetProfile;
import org.shareok.deposit.target.TargetRegistry;
import org.shareok.deposit.vivo.VivoIri;
import org.shareok.deposit.vivo.VivoLinkWriter;
import org.shareok.deposit.vivo.VivoPublication;
import org.shareok.deposit.vivo.VivoPublicationReader;
import org.shareok.deposit.vivo.VivoReadException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Orchestrates deposits through the state machine. Every repository step is
 * recorded before the next begins, so a failure resumes from the last good step instead of
 * creating a second item.
 *
 * <p>Ambiguous outcomes (on DSpace 9.2, any 500) are reconciled against the repository before
 * anything is sent again: file uploads and completion against the Statement; entry creation (and
 * any retry of it, including after a timeout) against the depositor's deposits in the collection
 * ({@link DepositRecovery}). One match is adopted, none means it is safe to create, several go to
 * staff.
 *
 * <p>Duplicate works are refused against the service's own records (database constraints) and,
 * where the target supports it, the repository's existing items ({@link DoiLookup}): leniently when
 * a draft is created or edited (a failed lookup is logged; submit checks again), strictly on submit
 * (a lookup that cannot run blocks the submit).
 */
@Service
public class DepositService {

    private static final Logger log = LoggerFactory.getLogger(DepositService.class);

    private final DepositRepository repo;
    private final TargetRegistry targets;
    private final FileStaging staging;
    private final DepositProperties props;
    private final Clock clock;
    private final VivoPublicationReader vivo;
    private final VivoLinkWriter vivoLinks;
    private final org.shareok.deposit.authz.AuthorshipPolicy authorship;
    private final org.shareok.deposit.metrics.DepositMeters meters;
    private final ConcurrentHashMap<String, MetadataCrosswalk> crosswalks = new ConcurrentHashMap<>();
    /** How long the repository must keep reporting a deposit as rejected before it is marked REJECTED. */
    private final Duration rejectionConfirmAfter;
    private final UploadLimits uploadLimits;
    /** Drafts untouched this long are withdrawn (zero: never). */
    private final Duration draftExpireAfter;

    /**
     * How much one deposit may hold in staging ({@code deposit.uploads.*}), on top of the
     * repository's own per-file limit. Without it a single draft could fill the staging disk.
     */
    public record UploadLimits(int maxFiles, long maxTotalBytes) {
        public long maxTotalMb() {
            return maxTotalBytes / (1024 * 1024);
        }
    }

    public UploadLimits uploadLimits() {
        return uploadLimits;
    }

    public DepositService(DepositRepository repo, TargetRegistry targets, FileStaging staging,
                          DepositProperties props, Clock clock, VivoPublicationReader vivo,
                          VivoLinkWriter vivoLinks, org.shareok.deposit.authz.AuthorshipPolicy authorship,
                          org.shareok.deposit.metrics.DepositMeters meters,
                          @org.springframework.beans.factory.annotation.Value("${deposit.rejection-confirm-after:}")
                          Duration rejectionConfirmAfter,
                          @org.springframework.beans.factory.annotation.Value("${deposit.uploads.max-files:20}")
                          int maxFiles,
                          @org.springframework.beans.factory.annotation.Value("${deposit.uploads.max-total-size:2GB}")
                          org.springframework.util.unit.DataSize maxTotalSize,
                          @org.springframework.beans.factory.annotation.Value("${deposit.drafts.expire-after:90d}")
                          Duration draftExpireAfter) {
        if (draftExpireAfter.isNegative()) {
            throw new IllegalArgumentException("deposit.drafts.expire-after must not be negative (0 switches expiry off)");
        }
        this.draftExpireAfter = draftExpireAfter;
        if (maxFiles < 1 || maxTotalSize.toBytes() < 1) {
            throw new IllegalArgumentException("deposit.uploads.max-files and .max-total-size must be positive");
        }
        this.uploadLimits = new UploadLimits(maxFiles, maxTotalSize.toBytes());
        // by default one status poll interval: the worker's next poll of the deposit confirms it
        this.rejectionConfirmAfter = rejectionConfirmAfter != null ? rejectionConfirmAfter : props.statusPollInterval();
        this.meters = meters;
        this.authorship = authorship;
        this.vivo = vivo;
        this.vivoLinks = vivoLinks;
        this.repo = repo;
        this.targets = targets;
        this.staging = staging;
        this.props = props;
        this.clock = clock;
    }

    /** What the wizard sends to create or edit a draft. */
    public record DraftInput(TargetId targetId, PublicationRecord record, boolean rightsAttested,
                             boolean metadataOnly) {
    }

    /**
     * Who the repository will see as the depositor, and where they may deposit (collections follow
     * the depositor's repository permissions). {@code fallback} means the
     * researcher has no repository account, or no collection there, and the designated account is
     * used; {@code reason} says which.
     */
    public record Depositor(String repositoryLogin, boolean fallback, String reason,
                            List<org.shareok.deposit.target.ServiceDescription.CollectionInfo> collections) {
    }

    /**
     * Asks the repository, On-Behalf-Of the researcher, which collections they may deposit to.
     * None (no account, or no collection): the designated fallback account is used instead.
     *
     * @throws CannotDepositException if neither can deposit anywhere
     * @throws TargetUnavailableException if the repository could not be asked
     */
    public Depositor resolveDepositor(TargetId targetId, Actor actor) {
        DepositTarget target = targets.get(targetId);
        TargetProfile profile = profile(targetId);
        String name = profile.name();
        String reason;
        try {
            String login = actor.repositoryLogin();
            if (login != null && !login.isBlank()) {
                Optional<org.shareok.deposit.target.ServiceDescription> mine = target.describeFor(login);
                if (mine.isPresent() && !mine.get().collections().isEmpty()) {
                    return new Depositor(login, false, null, mine.get().collections());
                }
                reason = mine.isEmpty() ? "no " + name + " account" : "no " + name + " collection they may submit to";
            } else {
                reason = "no " + name + " account known for them";
            }
            // the repository's own designated account, else the service-wide default
            String fallback = profile.fallbackLogin() != null ? profile.fallbackLogin() : props.fallbackRepositoryLogin();
            if (fallback == null || fallback.isBlank()) {
                throw new CannotDepositException("You cannot deposit to " + name + " yet (" + reason + "). Please "
                        + "contact the library.");
            }
            Optional<org.shareok.deposit.target.ServiceDescription> fb = target.describeFor(fallback);
            if (fb.isEmpty() || fb.get().collections().isEmpty()) {
                log.error("ALERT the designated fallback account {} cannot deposit to any collection on {}", fallback,
                        targetId);
                throw new CannotDepositException("Deposits for researchers without a " + name + " account are not set up "
                        + "correctly. Please contact the library.");
            }
            return new Depositor(fallback, true, reason, fb.get().collections());
        } catch (DepositTargetException e) {
            throw new TargetUnavailableException(name + " could not be asked where you may deposit: "
                    + e.getMessage(), e);
        }
    }

    /** The collections the draft's depositor may deposit to (for the collection choice). */
    public List<org.shareok.deposit.target.ServiceDescription.CollectionInfo> collectionsFor(Deposit d) {
        try {
            return targets.get(d.targetId()).describeFor(d.depositorLogin())
                    .map(org.shareok.deposit.target.ServiceDescription::collections).orElse(List.of());
        } catch (DepositTargetException e) {
            throw new TargetUnavailableException(profile(d.targetId()).name() + " could not be asked where you may deposit", e);
        }
    }

    /** Moves a draft to another collection, which must be one its depositor may deposit to. */
    public Deposit chooseCollection(UUID id, java.net.URI collection, Actor actor) {
        Deposit d = owned(id, actor);
        if (!d.state().isEditable()) {
            throw new IllegalTransitionException("deposit is " + d.state() + " and can no longer be changed");
        }
        if (collectionsFor(d).stream().noneMatch(c -> c.iri().equals(collection))) {
            throw new IllegalArgumentException("not a collection you may deposit to");
        }
        return repo.updateCollection(id, collection, actor.id());
    }

    // ---------------------------------------------------------------- drafts

    public Deposit create(DraftInput in, Actor actor) {
        TargetProfile profile = profile(in.targetId());
        requireMetadataOnlyAllowed(profile, in.metadataOnly());
        Depositor depositor = resolveDepositor(in.targetId(), actor);
        checkRepositoryForDoi(in.targetId(), in.record().doi(), false, depositor.fallback() ? null
                : new DepositorScope(depositor.repositoryLogin(), depositor.collections().stream()
                        .map(c -> c.iri()).toList(), java.util.Set.of()));
        // The profile's default collection when the depositor may use it, else the first they may.
        java.net.URI collection = depositor.collections().stream().map(c -> c.iri())
                .filter(profile.defaultCollection()::equals).findFirst()
                .orElse(depositor.collections().get(0).iri());
        return repo.insert(UUID.randomUUID(), in.targetId(), in.record(), doiKey(in.record()), actor.id(),
                depositor.repositoryLogin(), in.rightsAttested(), in.metadataOnly(), collection,
                depositor.fallback() ? actor.describe() + "; " + depositor.reason() : null, actor.id());
    }

    /**
     * Starts a draft from a VIVO publication: the record is read from VIVO and the depositor reviews
     * and corrects it before submitting. The duplicate check runs first, so a
     * publication that is already being deposited costs no VIVO queries.
     *
     * <p>The authorship check (plan 7.4) runs here, before anything is asked of the repository: the
     * actor must be one of the publication's VIVO authors, or its proxy, or library staff
     * ({@link org.shareok.deposit.authz.AuthorshipPolicy}). Why is recorded on the deposit.
     *
     * @throws org.shareok.deposit.authz.NotAnAuthorException if none applies
     */
    public Deposit createFromVivo(TargetId targetId, String publicationUri, boolean rightsAttested,
                                  boolean metadataOnly, Actor actor) {
        String uri = vivo.validate(publicationUri).toString();
        repo.findActive(targetId, uri, null).ifPresent(existing -> {
            throw new DuplicateDepositException("an active deposit of this publication already exists on " + targetId);
        });
        VivoPublication pub = vivo.read(uri);
        org.shareok.deposit.authz.AuthorshipPolicy.Basis basis = authorship.authorize(actor, pub);
        Deposit d = create(new DraftInput(targetId, pub.record(), rightsAttested, metadataOnly), actor);
        return repo.recordAuthorization(d.id(), basis.describe(), actor.id());
    }

    /** The start page's question: may {@code actor} deposit this VIVO publication? (Throws if not.) */
    public org.shareok.deposit.authz.AuthorshipPolicy.Basis authorize(Actor actor, VivoPublication pub) {
        return authorship.authorize(actor, pub);
    }

    /** The active deposit of this publication on the target, whoever owns it (wizard: resume or refuse). */
    public Optional<Deposit> activeDepositOf(TargetId targetId, String sourceUri) {
        return repo.findActive(targetId, sourceUri, null);
    }

    public Deposit get(UUID id, Actor actor) {
        return owned(id, actor);
    }

    public List<Deposit> mine(Actor actor) {
        return repo.listByDepositor(actor.id());
    }

    /** The actor's deposits shown on (hidden = false) or hidden from (true) "My deposits". */
    public List<Deposit> mine(Actor actor, boolean hidden) {
        return repo.listByDepositor(actor.id(), hidden);
    }

    /**
     * Hides a finished deposit from its depositor's list ({@link DepositState#HIDEABLE}). Refused for
     * anything still in progress or with library staff: the list is where it is followed.
     */
    public Deposit hide(UUID id, Actor actor) {
        Deposit d = owned(id, actor);
        if (!DepositState.HIDEABLE.contains(d.state())) {
            throw new IllegalTransitionException("deposits that are still in progress or with library staff stay on "
                    + "your list until they are finished");
        }
        return repo.setHidden(id, true, actor.id());
    }

    public Deposit restoreToList(UUID id, Actor actor) {
        owned(id, actor);
        return repo.setHidden(id, false, actor.id());
    }

    public List<DepositFile> files(UUID id, Actor actor) {
        owned(id, actor);
        return repo.files(id);
    }

    public Deposit updateDraft(UUID id, DraftInput in, Actor actor) {
        Deposit d = owned(id, actor);
        if (!d.state().isEditable()) {
            throw new IllegalTransitionException("deposit is " + d.state() + " and can no longer be edited");
        }
        requireMetadataOnlyAllowed(profile(d.targetId()), in.metadataOnly());
        // Only a changed DOI needs asking about: every step saves the draft, and submit checks again.
        if (!java.util.Objects.equals(Doi.key(in.record().doi()), Doi.key(d.record().doi()))) {
            checkRepositoryForDoi(d.targetId(), in.record().doi(), false, depositorScope(d, false));
        }
        return repo.updateRecord(id, in.record(), doiKey(in.record()), in.rightsAttested(), in.metadataOnly(),
                actor.id());
    }

    public DepositFile addFile(UUID id, String filename, InputStream content, Actor actor) throws IOException {
        Deposit d = owned(id, actor);
        if (!d.state().isEditable()) {
            throw new IllegalTransitionException("deposit is " + d.state() + "; files can no longer be added");
        }
        long max = profile(d.targetId()).maxFileSizeMb() * 1024 * 1024;
        // Per-deposit limits, checked before a byte is written. (Two uploads at the same moment can
        // overshoot by one file; the limits bound disk use, they are not an exact quota.)
        List<DepositFile> held = repo.files(id);
        if (held.size() >= uploadLimits.maxFiles()) {
            throw new RejectedFileException("This deposit already has " + held.size() + " files, the most one "
                    + "deposit can have. Remove one before adding another, or put several files in one ZIP.");
        }
        long room = uploadLimits.maxTotalBytes() - held.stream().mapToLong(DepositFile::sizeBytes).sum();
        String overTotal = "This file would take the deposit over " + uploadLimits.maxTotalMb()
                + " MB in total. Remove a file first, or contact the library about large deposits.";
        if (room <= 0) {
            throw new RejectedFileException(overTotal);
        }
        FileStaging.Staged s = room < max ? staging.stage(id, filename, content, room, overTotal)
                : staging.stage(id, filename, content, max);
        DepositFile f = new DepositFile(s.fileId(), id, s.filename(), s.contentType(), s.size(), s.md5Hex(),
                s.storageKey(), 0, null);
        try {
            repo.insertFile(f);
        } catch (RuntimeException e) {
            staging.delete(s.storageKey());
            throw e;
        }
        if (d.state() == DepositState.VALIDATED) {
            repo.transition(id, DepositState.VALIDATED, DepositState.DRAFT, actor.id(), "add file", f.filename());
        }
        repo.clearFilesExpired(id);
        repo.event(id, actor.id(), "add file", null, null, "ok", f.filename() + " " + f.sizeBytes() + " bytes");
        return f;
    }

    // ---------------------------------------------------------------- retention (plan 7.5)

    /** States whose staged files may still be sent. Every other state's files are deleted. */
    static final java.util.Set<DepositState> HOLDS_FILES = java.util.EnumSet.of(DepositState.DRAFT,
            DepositState.VALIDATED, DepositState.ENTRY_CREATED, DepositState.FILES_SENT,
            DepositState.FAILED_RETRYABLE, DepositState.FAILED_PERMANENT);

    /** How old an unreferenced file must be before the sweep deletes it: never an upload in flight. */
    static final Duration ORPHAN_GRACE = Duration.ofHours(1);

    /** What one sweep deleted. */
    public record SweepResult(int idleDeposits, int idleFiles, int orphanFiles) {
    }

    /**
     * Enforces staging retention (worker, hourly):
     * <ol>
     *   <li>Editable drafts (DRAFT, VALIDATED) with no activity for {@code deposit.staging-retention}
     *       lose their uploaded files. The draft and its details stay; the depositor is told on the
     *       Files step and must upload again.</li>
     *   <li>Files on disk that nothing may send any more are deleted: those of deposits that are
     *       SUBMITTED or later, WITHDRAWN, or gone from the database (a failed clean-up after submit
     *       only logs a warning), plus unfinished uploads and files with no database row.</li>
     * </ol>
     * Deposits being sent or awaiting staff (ENTRY_CREATED, FILES_SENT, FAILED_*) keep their files
     * whatever their age, because a retry needs them.
     */
    public SweepResult sweepStaging(int limit) {
        Instant now = clock.instant();
        Duration retention = props.stagingRetention();
        List<DepositRepository.ExpiredFile> expired = repo.expireIdleFiles(now.minus(retention), limit,
                Actor.WORKER.id(), "after " + human(retention) + " without activity");
        for (DepositRepository.ExpiredFile f : expired) {
            try {
                staging.delete(f.storageKey());
            } catch (IOException e) {
                // the row is gone, so the orphan pass below retries it
                log.warn("deposit={} expired file not deleted yet: {}", f.depositId(), e.getMessage());
            }
        }
        long idleDeposits = expired.stream().map(DepositRepository.ExpiredFile::depositId).distinct().count();
        if (idleDeposits > 0) {
            log.info("staging retention: deleted {} file(s) of {} idle draft(s)", expired.size(), idleDeposits);
        }

        int orphans = 0;
        Instant graceCutoff = now.minus(ORPHAN_GRACE);
        try {
            for (UUID id : staging.depositDirs()) {
                Optional<Deposit> d = repo.find(id);
                boolean keepAny = d.isPresent() && HOLDS_FILES.contains(d.get().state());
                java.util.Set<String> referenced = keepAny ? repo.storageKeys(id) : java.util.Set.of();
                for (FileStaging.Entry e : staging.entries(id)) {
                    if ((!keepAny || !referenced.contains(e.storageKey())) && e.modified().isBefore(graceCutoff)) {
                        staging.delete(e.storageKey());
                        orphans++;
                    }
                }
                if (!keepAny && staging.entries(id).isEmpty()) {
                    staging.deleteAll(id); // the now-empty directory
                }
            }
        } catch (IOException e) {
            log.warn("staging sweep stopped: {}", e.getMessage());
        }
        if (orphans > 0) {
            log.info("staging retention: deleted {} file(s) no deposit can send", orphans);
        }
        return new SweepResult((int) idleDeposits, expired.size(), orphans);
    }

    // ---------------------------------------------------------------- abandoned drafts

    /**
     * Withdraws drafts nobody has touched for {@code deposit.drafts.expire-after} (worker, hourly),
     * so an abandoned draft does not keep its publication and DOI from being deposited by anyone
     * else for ever. Nothing was sent to the repository for a draft, so withdrawing is local: the
     * slot is released and its staged files deleted; the details stay on record.
     *
     * @return how many drafts were withdrawn
     */
    public int expireIdleDrafts(int limit) {
        if (draftExpireAfter.isZero()) {
            return 0;
        }
        List<UUID> withdrawn = repo.withdrawIdleDrafts(clock.instant().minus(draftExpireAfter), limit,
                Actor.WORKER.id(), human(draftExpireAfter));
        withdrawn.forEach(this::cleanupStaging);
        if (!withdrawn.isEmpty()) {
            log.info("idle drafts: {} withdrawn after {} without activity", withdrawn.size(), human(draftExpireAfter));
        }
        return withdrawn.size();
    }

    private static String human(Duration d) {
        return d.toHours() % 24 == 0 && d.toDays() > 0 ? d.toDays() + " day" + (d.toDays() == 1 ? "" : "s")
                : d.toString();
    }

    public void removeFile(UUID id, UUID fileId, Actor actor) throws IOException {
        Deposit d = owned(id, actor);
        if (!d.state().isEditable()) {
            throw new IllegalTransitionException("deposit is " + d.state() + "; files can no longer be removed");
        }
        DepositFile f = repo.file(id, fileId).orElseThrow(NotAllowedException::new);
        repo.deleteFile(fileId);
        staging.delete(f.storageKey());
        if (d.state() == DepositState.VALIDATED) {
            // what was validated has changed: submit must check again (e.g. that a file is attached)
            repo.transition(id, DepositState.VALIDATED, DepositState.DRAFT, actor.id(), "remove file", f.filename());
        }
        repo.event(id, actor.id(), "remove file", null, null, "ok", f.filename());
    }

    // ---------------------------------------------------------------- submission

    /** Validates (if still a draft) and runs every SWORD step through completion. */
    public Deposit submit(UUID id, Actor actor) {
        Deposit d = owned(id, actor);
        reauthorize(d, actor);
        if (d.state().isEditable()) {
            // Checked on every submit, also of a deposit an earlier submit already validated (and
            // could not send): nothing goes to the repository on the strength of an old check.
            boolean metadataOnlyAllowed = profile(d.targetId()).metadataOnly();
            List<DepositValidator.Problem> problems = DepositValidator.validate(d, repo.files(id),
                    metadataOnlyAllowed);
            if (!problems.isEmpty()) {
                if (d.state() == DepositState.VALIDATED) {
                    repo.transition(id, DepositState.VALIDATED, DepositState.DRAFT, actor.id(), "validate",
                            "no longer valid");
                }
                throw new ValidationFailedException(problems);
            }
        }
        if (d.state() == DepositState.DRAFT) {
            boolean metadataOnlyAllowed = profile(d.targetId()).metadataOnly();
            List<DepositValidator.Problem> problems;
            d = repo.transition(id, DepositState.DRAFT, DepositState.VALIDATED, actor.id(), "validate", null);
            // The retention sweep may have deleted the files between the check above and the
            // transition. Now VALIDATED with a fresh updated_at, the sweep can no longer touch it,
            // so this second look is final.
            problems = DepositValidator.validate(d, repo.files(id), metadataOnlyAllowed);
            if (!problems.isEmpty()) {
                repo.transition(id, DepositState.VALIDATED, DepositState.DRAFT, actor.id(), "validate",
                        "files changed during submit");
                throw new ValidationFailedException(problems);
            }
        }
        if (d.state() != DepositState.VALIDATED) {
            throw new IllegalTransitionException("deposit is " + d.state() + " and cannot be submitted");
        }
        requireNotPaused(d.targetId());
        checkRepositoryForDoi(d.targetId(), d.record().doi(), true, depositorScope(d, true));
        return advance(id, actor);
    }

    /**
     * "On every state-changing call" (plan 7.4): ownership is checked on each one; the authorship
     * that ownership rests on is checked again against VIVO's current authors before anything goes
     * to the repository, since VIVO can change while a draft waits. Staff decisions don't depend on VIVO.
     */
    private void reauthorize(Deposit d, Actor actor) {
        String was = d.authorizedAs();
        if (was == null || was.equals("staff") || !d.state().isEditable()) {
            return;
        }
        org.shareok.deposit.authz.AuthorshipPolicy.Basis now = authorship.authorize(actor, vivo.read(d.sourceUri()));
        if (!now.describe().equals(was)) {
            repo.recordAuthorization(d.id(), now.describe(), actor.id());
        }
    }

    /**
     * Resumes a failed deposit from its last good state now (worker for FAILED_RETRYABLE, staff for
     * both). Refused while its target is paused: the call would only fail again and spend an attempt.
     */
    public Deposit retry(UUID id, Actor actor) {
        Deposit d = owned(id, actor);
        if (d.state() == DepositState.FAILED_PERMANENT && !actor.staff()) {
            throw new NotAllowedException();
        }
        if (d.state() != DepositState.FAILED_RETRYABLE && d.state() != DepositState.FAILED_PERMANENT) {
            throw new IllegalTransitionException("deposit is " + d.state() + ", not failed");
        }
        requireNotPaused(d.targetId());
        meters.retry(d.targetId(), actor == Actor.WORKER);
        DepositState resume = d.lastGoodState() == null ? DepositState.VALIDATED : d.lastGoodState();
        repo.transition(id, d.state(), resume, actor.id(), "retry", "attempt " + (d.attempts() + 1));
        return advance(id, actor);
    }

    /**
     * Runs the remaining steps until the deposit is SUBMITTED, or a step fails.
     *
     * <p>Only one caller at a time sends a deposit: the steps are claimed first
     * ({@link DepositRepository#claimSending}), so a second submit, a retry or a staff "continue"
     * arriving meanwhile is refused instead of creating a second item or a second copy of a file.
     * The claim is renewed before every repository step and file.
     *
     * @throws ConcurrentChangeException if the deposit is being sent by someone else right now
     */
    Deposit advance(UUID id, Actor actor) {
        Duration lease = props.worker().lease();
        UUID claim = repo.claimSending(id, lease).orElseThrow(
                () -> new ConcurrentChangeException("deposit " + id + " is being sent right now"));
        Runnable keepClaim = () -> {
            if (!repo.renewSending(id, claim, lease)) {
                throw new ConcurrentChangeException("deposit " + id + " was taken over by another sender");
            }
        };
        try {
            while (true) {
                Deposit d = repo.get(id);
                DepositTarget target = targets.get(d.targetId());
                try {
                    switch (d.state()) {
                        case VALIDATED -> {
                            keepClaim.run();
                            createEntry(d, target, actor);
                        }
                        case ENTRY_CREATED -> sendFiles(d, target, actor, keepClaim);
                        case FILES_SENT -> {
                            keepClaim.run();
                            complete(d, target, actor);
                        }
                        default -> {
                            return d;
                        }
                    }
                } catch (DepositTargetException e) {
                    return handleFailure(d, e, actor);
                } catch (ConcurrentChangeException | IllegalTransitionException e) {
                    throw e; // someone else moved it: theirs to finish
                } catch (RuntimeException e) {
                    // Anything else (a bug, an answer we could not read) must not leave the deposit
                    // part-way with nothing recorded. The outcome of the step is unknown, so it is
                    // retried with reconciliation, like any ambiguous answer.
                    log.error("deposit={} state={} unexpected error in a send step", d.id(), d.state(), e);
                    return handleFailure(d, new DepositTargetException(ErrorClass.AMBIGUOUS, 0,
                            "unexpected error: " + e, e), actor);
                }
            }
        } finally {
            repo.releaseSending(id, claim);
        }
    }

    /**
     * Puts a deposit whose sending stopped part-way (worker; {@link DepositRepository#stuckUnclaimed})
     * back on the ordinary retry path: it is recorded as a failed attempt with an unknown outcome,
     * so the worker retries it with back-off, reconciling against the repository first, and after
     * {@code deposit.max-attempts} it goes to staff like any other failure. Counting it as an
     * attempt is what stops a deposit that brings the service down from being resumed for ever.
     *
     * @return false if someone is sending it after all, or it has moved on
     */
    public boolean failStuck(UUID id) {
        Optional<UUID> claim = repo.claimSending(id, props.worker().lease());
        if (claim.isEmpty()) {
            return false;
        }
        try {
            Deposit d = repo.get(id);
            if (!DepositState.RESUMABLE.contains(d.state())) {
                return false;
            }
            handleFailure(d, new DepositTargetException(ErrorClass.AMBIGUOUS, 0, "sending stopped at " + d.state()
                    + " without finishing or failing (the service was stopped, or an error went unrecorded); "
                    + "it will be checked against the repository and resumed"), Actor.WORKER);
            return true;
        } finally {
            repo.releaseSending(id, claim.get());
        }
    }

    private void createEntry(Deposit d, DepositTarget target, Actor actor) {
        DepositRecovery recovery = target instanceof DepositRecovery r ? r : null;
        // Recorded before the POST below, so an attempt whose answer never arrived (a crash, an
        // exception) is known about even though it counted no failure.
        boolean attemptedBefore = repo.markEntryAttempt(d.id());
        if ((d.attempts() > 0 || attemptedBefore) && recovery != null) {
            // An earlier attempt may have created the item without our hearing about it.
            Optional<DepositHandle> earlier = recover(d, recovery);
            if (earlier.isPresent()) {
                repo.recordEntry(d.id(), earlier.get(), actor.id(), "reconcile entry");
                return;
            }
        }
        MetadataCrosswalk cw = crosswalk(profile(d.targetId()));
        org.shareok.deposit.target.TargetMetadata md = cw.map(d.record());
        if (d.viaFallback()) {
            // Who the deposit is really for, since the repository sees the designated account.
            List<org.shareok.deposit.target.TargetMetadata.Field> fields = new java.util.ArrayList<>(md.fields());
            fields.add(new org.shareok.deposit.target.TargetMetadata.Field(org.shareok.deposit.target.TargetMetadata.DCTERMS,
                    "provenance", "Deposited from VIVO through SwordBridge's designated account on "
                    + "behalf of " + d.fallbackFor() + "."));
            md = new org.shareok.deposit.target.TargetMetadata(fields);
        }
        DepositRequest req = new DepositRequest(d.collectionIri(), md, d.slug(), d.depositorLogin());
        try {
            repo.recordEntry(d.id(), target.createDeposit(req), actor.id());
        } catch (DepositTargetException e) {
            boolean unknownOutcome = e.errorClass() == ErrorClass.AMBIGUOUS || e.errorClass() == ErrorClass.RETRYABLE;
            if (!unknownOutcome) {
                throw e;
            }
            if (recovery == null) {
                if (e.errorClass() == ErrorClass.RETRYABLE) {
                    throw e;
                }
                throw new DepositTargetException(ErrorClass.PERMANENT, e.httpStatus(), e.getMessage()
                        + " — needs staff reconciliation: search the repository for dc.identifier.slug " + d.slug(), e);
            }
            Optional<DepositHandle> landed;
            try {
                landed = recover(d, recovery);
            } catch (DepositTargetException lookup) {
                throw new DepositTargetException(ErrorClass.PERMANENT, e.httpStatus(), e.getMessage()
                        + " — and the repository could not be checked (" + lookup.getMessage() + "); needs staff "
                        + "reconciliation: search for dc.identifier.slug " + d.slug(), e);
            }
            if (landed.isPresent()) {
                repo.recordEntry(d.id(), landed.get(), actor.id(), "reconcile entry");
                return;
            }
            throw new DepositTargetException(ErrorClass.RETRYABLE, e.httpStatus(),
                    e.getMessage() + " — no item was created, safe to retry", e);
        }
    }

    /**
     * The repository's deposit of this publication that no other deposit of ours owns, if exactly
     * one exists. Several mean earlier attempts already duplicated it: staff must keep one.
     */
    private Optional<DepositHandle> recover(Deposit d, DepositRecovery recovery) {
        List<DepositHandle> unknown = recovery.findDeposits(d.collectionIri(), d.sourceUri(), d.depositorLogin())
                .stream().filter(h -> !repo.editIriKnown(d.targetId(), h.editIri().toString())).toList();
        if (unknown.size() > 1) {
            throw new DepositTargetException(ErrorClass.PERMANENT, 0, unknown.size()
                    + " repository items match this publication: " + unknown.stream().map(h -> h.editIri().toString())
                    .toList() + " — staff must keep one and delete the others");
        }
        return unknown.stream().findFirst();
    }

    /**
     * Refuses a DOI the repository already holds. {@code strict} (submit): a lookup that cannot run
     * blocks; otherwise (drafts) it is logged and submit checks again.
     */
    /**
     * Whose own items the DOI check also searches (their workspace, review and restricted items):
     * the depositor's repository login and the collections they may submit to. Null = the public
     * search only, as for the fallback account, whose deposits all come through this service and
     * are guarded by its own database.
     */
    private record DepositorScope(String login, List<java.net.URI> collections, java.util.Set<java.net.URI> ignore) {
    }

    private DepositorScope depositorScope(Deposit d, boolean strict) {
        if (d.viaFallback() || d.depositorLogin() == null || Doi.key(d.record().doi()) == null) {
            return null;
        }
        List<java.net.URI> collections;
        try {
            collections = collectionsFor(d).stream().map(c -> c.iri()).toList();
        } catch (TargetUnavailableException e) {
            if (strict) {
                throw e;
            }
            log.warn("target={} depositor DOI check skipped for a draft: {}", d.targetId(), e.getMessage());
            return null;
        }
        // the deposit's own entry (a resumed deposit) is not a duplicate of itself
        return new DepositorScope(d.depositorLogin(), collections,
                d.handle() == null ? java.util.Set.of() : java.util.Set.of(d.handle().editIri()));
    }

    /**
     * Refuses a DOI the repository already holds: public items (anyone can see them) and, with a
     * {@code scope}, the depositor's own items in any state. Lenient for drafts (a lookup that can't
     * run is logged), strict on submit (it blocks).
     */
    private void checkRepositoryForDoi(TargetId targetId, String doi, boolean strict, DepositorScope scope) {
        if (Doi.key(doi) == null || !(targets.get(targetId) instanceof DoiLookup lookup)) {
            return;
        }
        List<DoiLookup.ExistingItem> found;
        try {
            found = new java.util.ArrayList<>(lookup.findByDoi(doi));
            if (scope != null) {
                for (DoiLookup.ExistingItem i : lookup.findDepositorItemsByDoi(doi, scope.login(), scope.collections(),
                        scope.ignore(), strict)) {
                    if (found.stream().noneMatch(f -> f.identifier().equals(i.identifier()))) {
                        found.add(i); // the public search finds a published one too
                    }
                }
            }
        } catch (DepositTargetException e) {
            if (strict) {
                if (e.errorClass() == ErrorClass.PERMANENT) {
                    // not an outage: this DOI check can never complete (too much to search), so
                    // every submit of this deposit is refused until a person steps in
                    log.error("ALERT target={} the duplicate check cannot be completed, submit refused: {}", targetId,
                            e.getMessage());
                }
                throw new TargetUnavailableException("the repository could not be checked for this DOI: "
                        + e.getMessage(), e);
            }
            log.warn("target={} DOI check skipped for a draft: {}", targetId, e.getMessage());
            return;
        }
        if (!found.isEmpty()) {
            DoiLookup.ExistingItem first = found.get(0);
            throw new DuplicateDepositException(first.url() != null
                    ? "this DOI is already in the repository: " + first.url()
                    : "the depositor already has an item with this DOI in the repository ("
                            + describeState(first.state()) + ")", found);
        }
    }

    private void sendFiles(Deposit d, DepositTarget target, Actor actor, Runnable keepClaim) {
        List<DepositFile> pending = repo.files(d.id()).stream().filter(f -> !f.sent()).toList();
        DepositStatus remote = null;
        for (DepositFile f : pending) {
            keepClaim.run();
            int attempt = repo.bumpFileAttempts(f.id());
            if (attempt > 1) {
                // A previous try may have landed without us recording it: check before re-sending,
                // or the repository ends up with two copies.
                remote = remote != null ? remote : target.status(d.handle(), d.depositorLogin());
                if (remote.fileNames().contains(f.filename())) {
                    repo.markFileSent(f.id());
                    repo.event(d.id(), actor.id(), "reconcile file", null, null, "ok",
                            f.filename() + " already in the repository");
                    continue;
                }
            }
            StagedFile sf = new StagedFile(f.filename(), f.contentType(), f.sizeBytes(), f.md5(),
                    staging.path(f.storageKey()));
            try {
                target.addFile(d.handle(), sf, d.depositorLogin());
            } catch (DepositTargetException e) {
                if (e.errorClass() != ErrorClass.AMBIGUOUS) {
                    throw e;
                }
                remote = target.status(d.handle(), d.depositorLogin());
                if (!remote.fileNames().contains(f.filename())) {
                    // Not there: on DSpace 9.2 this is most likely a checksum mismatch reported as 500.
                    // The plan allows one re-send; after that it is permanent.
                    throw new DepositTargetException(attempt < 2 ? ErrorClass.RETRYABLE : ErrorClass.PERMANENT,
                            e.httpStatus(), e.getMessage(), e);
                }
            }
            repo.markFileSent(f.id());
            repo.event(d.id(), actor.id(), "send file", null, null, "ok", f.filename());
        }
        repo.transition(d.id(), DepositState.ENTRY_CREATED, DepositState.FILES_SENT, actor.id(), "files sent",
                pending.size() + " file(s)");
    }

    private void complete(Deposit d, DepositTarget target, Actor actor) {
        try {
            target.complete(d.handle(), d.depositorLogin());
        } catch (DepositTargetException e) {
            if (e.errorClass() != ErrorClass.AMBIGUOUS) {
                throw e;
            }
            RemoteState s = target.status(d.handle(), d.depositorLogin()).state();
            if (s != RemoteState.IN_REVIEW && s != RemoteState.ARCHIVED) {
                throw new DepositTargetException(ErrorClass.RETRYABLE, e.httpStatus(), e.getMessage(), e);
            }
        }
        repo.transition(d.id(), DepositState.FILES_SENT, DepositState.SUBMITTED, actor.id(), "complete", null);
        cleanupStaging(d.id());
    }

    private Deposit handleFailure(Deposit d, DepositTargetException e, Actor actor) {
        ErrorClass ec = e.errorClass();
        log.warn("deposit={} target={} state={} failed: {} {}", d.id(), d.targetId(), d.state(), ec, e.getMessage());
        if (ec == ErrorClass.CONFIGURATION) {
            repo.pauseTarget(d.targetId(), e.getMessage(), actor.id());
            log.error("ALERT target {} paused: {}", d.targetId(), e.getMessage());
        }
        boolean retryable = ec == ErrorClass.RETRYABLE || ec == ErrorClass.AMBIGUOUS || ec == ErrorClass.CONFIGURATION;
        boolean exhausted = d.attempts() + 1 >= props.maxAttempts();
        DepositState to = retryable && !exhausted ? DepositState.FAILED_RETRYABLE : DepositState.FAILED_PERMANENT;
        Instant next = to == DepositState.FAILED_RETRYABLE ? clock.instant().plus(backoff(d.attempts())) : null;
        return repo.fail(d.id(), d.state(), to, ec.name(), e.getMessage(), next, actor.id(), "step " + d.state());
    }

    Duration backoff(int attemptsSoFar) {
        List<Duration> b = props.retryBackoff();
        Duration base = b.get(Math.min(attemptsSoFar, b.size() - 1));
        long jitter = (long) (base.toMillis() * 0.2 * (ThreadLocalRandom.current().nextDouble() * 2 - 1));
        return base.plusMillis(jitter);
    }

    // ---------------------------------------------------------------- after submission

    /**
     * Polls a SUBMITTED deposit: archived (with its handle, then linked from VIVO) or rejected by a
     * reviewer. For an ARCHIVED deposit not yet linked, retries the VIVO link.
     *
     * <p>REJECTED frees the publication for a new deposit, so it is never
     * decided on one answer. The repository must report the item as returned to the workspace, or
     * as deleted, on two polls at least {@code deposit.rejection-confirm-after} apart (default: the
     * status poll interval); in between the deposit stays SUBMITTED, and one answer that it is in
     * review again voids the sighting. (The adapter separately refuses to read "deleted" from a
     * repository whose SWORD interface is not answering at all.)
     */
    public Deposit refresh(UUID id, Actor actor) {
        Deposit d = actor.staff() ? repo.get(id) : owned(id, actor);
        if (d.state() == DepositState.ARCHIVED) {
            return linkInVivo(id, actor);
        }
        if (d.state() != DepositState.SUBMITTED) {
            return d;
        }
        DepositStatus s;
        try {
            s = targets.get(d.targetId()).status(d.handle(), d.depositorLogin());
        } catch (DepositTargetException e) {
            if (e.errorClass() == ErrorClass.CONFIGURATION) {
                repo.pauseTarget(d.targetId(), e.getMessage(), actor.id());
            }
            log.warn("deposit={} status poll failed: {} {}", d.id(), e.errorClass(), e.getMessage());
            repo.touch(id);
            return d;
        }
        return switch (s.state()) {
            case ARCHIVED -> {
                repo.recordArchived(id, s.identifier(), actor.id());
                yield linkInVivo(id, actor);
            }
            // DSpace XML workflow returns a rejected item to the submitter's workspace.
            case IN_PROGRESS -> rejectIfConfirmed(d, "IN_PROGRESS", "returned to the workspace by a reviewer", actor);
            case GONE -> rejectIfConfirmed(d, "GONE", "deleted from the repository", actor);
            default -> {
                repo.clearRejectionSeen(id, actor.id());
                yield d;
            }
        };
    }

    private Deposit rejectIfConfirmed(Deposit d, String seenAs, String detail, Actor actor) {
        DepositRepository.RejectionSighting s = repo.noteRejectionSeen(d.id(), seenAs, rejectionConfirmAfter, actor.id());
        if (!s.confirmed()) {
            log.info("deposit={} the repository reports it as {}; waiting {} to confirm before rejecting", d.id(),
                    seenAs, rejectionConfirmAfter);
            return repo.get(d.id());
        }
        return repo.transition(d.id(), DepositState.SUBMITTED, DepositState.REJECTED, actor.id(), "rejected", detail);
    }

    /**
     * Puts a wrongly REJECTED deposit back in review (staff, via {@link OperatorService}). Allowed
     * only if the repository itself still has the item in review or archived; an archived one is
     * then picked up at once (ARCHIVED, linked from VIVO).
     *
     * @throws IllegalTransitionException if the repository does not have the item in review or archived
     * @throws DuplicateDepositException  if the publication or DOI has been deposited again meanwhile
     */
    Deposit reopenRejected(UUID id, Actor actor) {
        Deposit d = repo.get(id);
        if (d.state() != DepositState.REJECTED) {
            throw new IllegalTransitionException("deposit is " + d.state() + ", not returned");
        }
        if (d.handle() == null) {
            throw new IllegalTransitionException("deposit has no item in the repository");
        }
        requireNotPaused(d.targetId());
        RemoteState remote = targets.get(d.targetId()).status(d.handle(), d.depositorLogin()).state();
        if (remote != RemoteState.IN_REVIEW && remote != RemoteState.ARCHIVED) {
            throw new IllegalTransitionException("the repository does not have this item in review or published ("
                    + describeState(remote) + "), so it stays returned");
        }
        repo.reopenRejected(id, actor.id(), "the repository reports it as " + remote);
        return refresh(id, actor);
    }

    /**
     * Writes the repository link back to the VIVO publication (ARCHIVED -> LINKED).
     * Not configured, or the deposit did not come from a VIVO publication: recorded as skipped once.
     * VIVO down: stays ARCHIVED, the worker retries.
     */
    public Deposit linkInVivo(UUID id, Actor actor) {
        Deposit d = repo.get(id);
        if (d.state() != DepositState.ARCHIVED || d.remoteIdentifier() == null || !vivoLinks.isConfigured()) {
            return d;
        }
        String url = profile(d.targetId()).itemUrlBase() + d.remoteIdentifier();
        VivoLinkWriter.Outcome outcome;
        try {
            outcome = vivoLinks.writeLink(d.sourceUri(), url, profile(d.targetId()).name());
        } catch (VivoIri.InvalidPublicationUriException e) {
            meters.vivoLink("skipped");
            repo.markLinkSkipped(id, "source is not a VIVO publication URI: " + e.getMessage(), actor.id());
            return repo.get(id);
        } catch (VivoReadException e) {
            meters.vivoLink(e.errorClass() == ErrorClass.CONFIGURATION ? "refused" : "failed");
            if (e.errorClass() == ErrorClass.CONFIGURATION) {
                log.error("ALERT VIVO write-back refused (credential or USE_SPARQL_UPDATE_API?): {}", e.getMessage());
            } else {
                log.warn("deposit={} VIVO link not written yet: {} {}", id, e.errorClass(), e.getMessage());
            }
            repo.touch(id);
            return repo.get(id);
        }
        meters.vivoLink(switch (outcome) {
            case NOT_A_PUBLICATION -> "skipped";
            case ALREADY_LINKED -> "already_linked";
            default -> "linked";
        });
        if (outcome == VivoLinkWriter.Outcome.NOT_A_PUBLICATION) {
            repo.markLinkSkipped(id, "VIVO has no publication " + d.sourceUri(), actor.id());
            return repo.get(id);
        }
        return repo.transition(id, DepositState.ARCHIVED, DepositState.LINKED, actor.id(), "link in VIVO",
                (outcome == VivoLinkWriter.Outcome.ALREADY_LINKED ? "already linked: " : "") + url);
    }

    /** Cancels a deposit before reviewers see it, deleting the in-progress item from the repository. */
    public Deposit withdraw(UUID id, Actor actor) {
        Deposit d = owned(id, actor);
        if (!d.state().isWithdrawable()) {
            throw new IllegalTransitionException("deposit is " + d.state() + " and can no longer be withdrawn");
        }
        if (d.handle() != null) {
            requireNotPaused(d.targetId());
            targets.get(d.targetId()).withdraw(d.handle(), d.depositorLogin());
        }
        Deposit out = repo.transition(id, d.state(), DepositState.WITHDRAWN, actor.id(), "withdraw", null);
        cleanupStaging(id);
        return out;
    }

    // ---------------------------------------------------------------- helpers

    private Deposit owned(UUID id, Actor actor) {
        Deposit d = repo.find(id).orElseThrow(NotAllowedException::new);
        if (!actor.staff() && !d.depositorId().equals(actor.id())) {
            throw new NotAllowedException();
        }
        return d;
    }

    /** An existing item's state in plain words, for duplicate messages. */
    public static String describeState(org.shareok.deposit.target.DepositStatus.RemoteState state) {
        if (state == null) {
            return "state unknown";
        }
        return switch (state) {
            case ARCHIVED -> "published";
            case IN_REVIEW -> "with library staff for review";
            case IN_PROGRESS -> "not yet submitted, in their workspace";
            case GONE -> "deleted";
            case WITHDRAWN -> "withdrawn";
            default -> "state unknown";
        };
    }

    /** A repository that wants files (profile {@code metadataOnly: false}) refuses details-only deposits. */
    private static void requireMetadataOnlyAllowed(TargetProfile p, boolean metadataOnly) {
        if (metadataOnly && !p.metadataOnly()) {
            throw new IllegalArgumentException(p.name() + " does not accept deposits without files");
        }
    }

    private TargetProfile profile(TargetId id) {
        return targets.profile(id).orElseThrow(() -> new IllegalArgumentException("unknown target " + id));
    }

    private MetadataCrosswalk crosswalk(TargetProfile p) {
        return crosswalks.computeIfAbsent(p.crosswalk(), YamlCrosswalk::load);
    }

    private void requireNotPaused(TargetId target) {
        repo.pauseReason(target).ifPresent(reason -> {
            throw new TargetPausedException("deposits to " + target + " are paused: " + reason);
        });
    }

    private static String doiKey(PublicationRecord r) {
        return YamlCrosswalk.normalizeDoi(r.doi());
    }

    private void cleanupStaging(UUID id) {
        try {
            staging.deleteAll(id);
        } catch (IOException e) {
            log.warn("deposit={} staged files not deleted: {}", id, e.getMessage());
        }
    }
}
