package org.shareok.deposit.api;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.shareok.deposit.domain.DepositState;
import org.shareok.deposit.domain.PublicationRecord;
import org.shareok.deposit.service.Actor;
import org.shareok.deposit.service.Deposit;
import org.shareok.deposit.service.DepositFile;
import org.shareok.deposit.service.DepositService;
import org.shareok.deposit.service.DepositService.DraftInput;
import org.shareok.deposit.target.TargetId;
import org.shareok.deposit.target.TargetProfile;
import org.shareok.deposit.target.TargetRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Deposit API used by the wizard and batch jobs (plan Appendix A). Every call re-checks that the
 * caller owns the deposit. {@code POST /api/deposits} takes the publication record directly for now;
 * once the VIVO connector exists it takes a VIVO publication URI instead.
 */
@RestController
@RequestMapping("/api")
public class DepositController {

    private final DepositService service;
    private final TargetRegistry targets;
    private final ActorResolver actors;

    public DepositController(DepositService service, TargetRegistry targets, ActorResolver actors) {
        this.service = service;
        this.targets = targets;
        this.actors = actors;
    }

    /**
     * A draft: either a full {@code record}, or (create only) a VIVO {@code publicationUri} whose
     * metadata pre-fills the draft.
     */
    public record DraftRequest(String targetId, PublicationRecord record, String publicationUri,
                               boolean rightsAttested, boolean metadataOnly) {
        DraftInput toInput() {
            if (targetId == null || record == null) {
                throw new IllegalArgumentException("targetId and record (or publicationUri) are required");
            }
            return new DraftInput(new TargetId(targetId), record, rightsAttested, metadataOnly);
        }
    }

    public record FileView(UUID id, String filename, String contentType, long sizeBytes, boolean sent) {
        static FileView of(DepositFile f) {
            return new FileView(f.id(), f.filename(), f.contentType(), f.sizeBytes(), f.sent());
        }
    }

    public record DepositView(UUID id, String targetId, DepositState state, PublicationRecord record,
                              boolean rightsAttested, boolean metadataOnly, String repositoryIdentifier,
                              String lastErrorClass, String lastError, Instant nextAttemptAt, List<FileView> files,
                              Instant createdAt, Instant updatedAt, boolean hidden) {
        static DepositView of(Deposit d, List<DepositFile> files) {
            return new DepositView(d.id(), d.targetId().value(), d.state(), d.record(), d.rightsAttested(),
                    d.metadataOnly(), d.remoteIdentifier(), d.lastErrorClass(), d.lastError(), d.nextAttemptAt(),
                    files.stream().map(FileView::of).toList(), d.createdAt(), d.updatedAt(), d.hidden());
        }
    }

    public record TargetView(String id, String defaultCollection) {
    }

    /** The CSRF token to send as {@code X-CSRF-TOKEN} on state-changing calls. */
    @GetMapping("/csrf")
    public CsrfToken csrf(CsrfToken token) {
        return token;
    }

    @GetMapping("/targets")
    public List<TargetView> targets() {
        return targets.all().stream()
                .flatMap(t -> targets.profile(t.id()).stream())
                .map(p -> new TargetView(p.id(), p.defaultCollection().toString()))
                .toList();
    }

    @PostMapping("/deposits")
    @ResponseStatus(HttpStatus.CREATED)
    public DepositView create(@RequestBody DraftRequest req, Authentication auth) {
        Actor a = actors.resolve(auth);
        Deposit d;
        if (req.record() == null && req.publicationUri() != null) {
            if (req.targetId() == null) {
                throw new IllegalArgumentException("targetId is required");
            }
            d = service.createFromVivo(new TargetId(req.targetId()), req.publicationUri(), req.rightsAttested(),
                    req.metadataOnly(), a);
        } else {
            // a record not read from VIVO can't be checked for authorship: library staff only
            if (!a.staff()) {
                throw new org.shareok.deposit.authz.NotAnAuthorException(
                        "Drafts from a record, not from a VIVO publication, are for library staff.");
            }
            d = service.create(req.toInput(), a);
        }
        return DepositView.of(d, List.of());
    }

    @GetMapping("/deposits")
    public List<DepositView> mine(Authentication auth) {
        Actor a = actors.resolve(auth);
        return service.mine(a).stream().map(d -> DepositView.of(d, service.files(d.id(), a))).toList();
    }

    @GetMapping("/deposits/{id}")
    public DepositView get(@PathVariable UUID id, Authentication auth) {
        Actor a = actors.resolve(auth);
        return view(service.get(id, a), a);
    }

    @PutMapping("/deposits/{id}/metadata")
    public DepositView update(@PathVariable UUID id, @RequestBody DraftRequest req, Authentication auth) {
        Actor a = actors.resolve(auth);
        return view(service.updateDraft(id, req.toInput(), a), a);
    }

    @PostMapping("/deposits/{id}/files")
    @ResponseStatus(HttpStatus.CREATED)
    public FileView addFile(@PathVariable UUID id, @RequestParam("file") MultipartFile file, Authentication auth)
            throws IOException {
        Actor a = actors.resolve(auth);
        return FileView.of(service.addFile(id, file.getOriginalFilename(), file.getInputStream(), a));
    }

    @DeleteMapping("/deposits/{id}/files/{fileId}")
    public ResponseEntity<Void> removeFile(@PathVariable UUID id, @PathVariable UUID fileId, Authentication auth)
            throws IOException {
        service.removeFile(id, fileId, actors.resolve(auth));
        return ResponseEntity.noContent().build();
    }

    /** Runs the SWORD steps through completion. Synchronous for now; the job worker retries failures. */
    @PostMapping("/deposits/{id}/submit")
    public DepositView submit(@PathVariable UUID id, Authentication auth) {
        Actor a = actors.resolve(auth);
        return view(service.submit(id, a), a);
    }

    @PostMapping("/deposits/{id}/withdraw")
    public DepositView withdraw(@PathVariable UUID id, Authentication auth) {
        Actor a = actors.resolve(auth);
        return view(service.withdraw(id, a), a);
    }

    /** Checks the repository now instead of waiting for the worker's next poll. */
    @PostMapping("/deposits/{id}/refresh")
    public DepositView refresh(@PathVariable UUID id, Authentication auth) {
        Actor a = actors.resolve(auth);
        return view(service.refresh(id, a), a);
    }

    private DepositView view(Deposit d, Actor a) {
        return DepositView.of(d, service.files(d.id(), a));
    }
}
