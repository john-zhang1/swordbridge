package org.shareok.deposit.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.shareok.deposit.domain.DepositState;
import org.shareok.deposit.target.DepositTarget;
import org.shareok.deposit.target.TargetId;
import org.shareok.deposit.target.TargetProfile;
import org.shareok.deposit.target.TargetRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * What library staff and operators need (plan 11 and its runbook topics): one overview of deposit
 * states and of what needs a person, and the actions that used to need SQL: pause and resume a
 * repository connection, retry a failed deposit, continue a stuck one. Every call is
 * staff-only ({@link NotStaffException}) and audited.
 */
@Service
public class OperatorService {

    private static final Logger log = LoggerFactory.getLogger(OperatorService.class);
    private static final int LIST_LIMIT = 100;

    private final DepositRepository repo;
    private final DepositService deposits;
    private final TargetRegistry targets;
    private final Clock clock;
    private final Duration stuckAfter;

    public OperatorService(DepositRepository repo, DepositService deposits, TargetRegistry targets,
                           Clock clock,
                           @Value("${deposit.operations.stuck-after:1h}") Duration stuckAfter) {
        this.repo = repo;
        this.deposits = deposits;
        this.targets = targets;
        this.clock = clock;
        this.stuckAfter = stuckAfter;
    }

    /** One repository connection: running or paused (why, since when), and its deposits by state. */
    public record TargetStatus(TargetId id, String name, boolean paused, String pauseReason, Instant pausedAt,
                               Map<DepositState, Integer> counts) {
    }

    /**
     * @param failedPermanent need staff: retry once the cause is fixed, or withdraw
     * @param retrying        will be retried automatically (unless their repository is paused)
     * @param stuck           part-way through sending and untouched for {@code deposit.operations.stuck-after}
     */
    public record Overview(List<TargetStatus> targets, List<Deposit> failedPermanent, List<Deposit> retrying,
                           List<Deposit> stuck, Duration stuckAfter) {
    }

    public Overview overview(Actor actor) {
        requireStaff(actor);
        Map<TargetId, DepositRepository.TargetPause> pauses = new LinkedHashMap<>();
        repo.pauses().forEach(p -> pauses.put(p.targetId(), p));
        Map<TargetId, Map<DepositState, Integer>> counts = new LinkedHashMap<>();
        for (DepositRepository.StateCount c : repo.countsByState()) {
            counts.computeIfAbsent(c.target(), t -> new java.util.EnumMap<>(DepositState.class)).put(c.state(), c.count());
        }
        List<TargetStatus> ts = new java.util.ArrayList<>();
        for (DepositTarget t : targets.all()) {
            TargetId id = t.id();
            DepositRepository.TargetPause p = pauses.get(id);
            ts.add(new TargetStatus(id, targets.profile(id).map(TargetProfile::name).orElse(id.value()), p != null,
                    p == null ? null : p.reason(), p == null ? null : p.pausedAt(),
                    counts.getOrDefault(id, Map.of())));
        }
        ts.sort(java.util.Comparator.comparing(TargetStatus::name));
        return new Overview(ts,
                repo.inStates(EnumSet.of(DepositState.FAILED_PERMANENT), LIST_LIMIT),
                repo.inStates(EnumSet.of(DepositState.FAILED_RETRYABLE), LIST_LIMIT),
                repo.stuck(clock.instant().minus(stuckAfter), LIST_LIMIT), stuckAfter);
    }

    /** Stops all calls to a repository, e.g. while its service account is being fixed. */
    public boolean pause(TargetId target, String reason, Actor actor) {
        requireStaff(actor);
        requireKnown(target);
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("say why deposits are paused");
        }
        boolean started = repo.pauseTarget(target, "paused by staff: " + reason.strip(), actor.id());
        if (started) {
            log.warn("ALERT target {} paused by {}: {}", target, actor.id(), reason.strip());
        }
        return started;
    }

    /** Lifts a pause; waiting retries for the repository become due at once. */
    public boolean resume(TargetId target, Actor actor) {
        requireStaff(actor);
        requireKnown(target);
        boolean was = repo.resumeTarget(target, actor.id());
        if (was) {
            log.info("target {} resumed by {}", target, actor.id());
        }
        return was;
    }

    /** Re-drives a failed deposit from its last good state, now (plan: "FAILED_PERMANENT (staff action)"). */
    public Deposit retry(UUID id, Actor actor) {
        requireStaff(actor);
        return deposits.retry(id, actor);
    }

    /**
     * Continues a deposit stuck part-way through sending (ENTRY_CREATED or FILES_SENT, untouched for
     * {@code deposit.operations.stuck-after}) from where it stopped. Refused for a recently changed
     * one, which a worker may still be sending.
     */
    public Deposit continueSending(UUID id, Actor actor) {
        requireStaff(actor);
        Deposit d = repo.get(id);
        if (d.state() != DepositState.ENTRY_CREATED && d.state() != DepositState.FILES_SENT) {
            throw new org.shareok.deposit.domain.IllegalTransitionException("deposit is " + d.state()
                    + ", not part-way through sending");
        }
        if (d.updatedAt().isAfter(clock.instant().minus(stuckAfter))) {
            throw new org.shareok.deposit.domain.IllegalTransitionException("deposit changed less than " + stuckAfter
                    + " ago and may still be sending");
        }
        if (repo.pauseReason(d.targetId()).isPresent()) {
            throw new TargetPausedException("deposits to " + d.targetId() + " are paused");
        }
        repo.event(id, actor.id(), "continue sending", null, null, "ok", "stuck in " + d.state() + " since "
                + d.updatedAt());
        return deposits.advance(id, actor);
    }

    /**
     * Puts a deposit that was marked returned (REJECTED) by mistake back in review, e.g. after the
     * repository wrongly reported its item as missing. Refused unless the repository still has the
     * item in review or archived.
     */
    public Deposit reopenRejected(UUID id, Actor actor) {
        requireStaff(actor);
        return deposits.reopenRejected(id, actor);
    }

    /** A deposit's full audit trail, for the staff view of its status page. */
    public List<DepositRepository.Event> history(UUID id, Actor actor) {
        requireStaff(actor);
        return repo.events(id);
    }

    /** A repository's pause and resume history, newest first. */
    public List<DepositRepository.Event> targetHistory(TargetId target, Actor actor) {
        requireStaff(actor);
        return repo.targetEvents(target, 20);
    }

    private static void requireStaff(Actor actor) {
        if (actor == null || !actor.staff()) {
            throw new NotStaffException();
        }
    }

    private void requireKnown(TargetId target) {
        if (targets.profile(target).isEmpty()) {
            throw new IllegalArgumentException("unknown repository " + target);
        }
    }
}
