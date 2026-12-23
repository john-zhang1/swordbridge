package org.shareok.deposit.service;

import java.time.Clock;
import java.util.UUID;
import org.shareok.deposit.DepositProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * DB-backed job worker: retries due FAILED_RETRYABLE deposits, polls SUBMITTED ones and links
 * ARCHIVED ones from VIVO; hourly, it enforces staging retention and withdraws abandoned drafts. Off unless
 * {@code deposit.worker.enabled=true}. Claims use a lease, so running several instances is safe.
 *
 * <p>A deposit whose sender died mid-send (it sits in ENTRY_CREATED, FILES_SENT, or VALIDATED with
 * an entry attempted, and nobody holds its send claim) is put back on the retry queue once it has
 * been untouched for {@code deposit.worker.lease}: no person is needed.
 */
@Component
@ConditionalOnProperty(name = "deposit.worker.enabled", havingValue = "true")
public class DepositWorker {

    private static final Logger log = LoggerFactory.getLogger(DepositWorker.class);
    private static final int BATCH = 20;

    private final DepositRepository repo;
    private final DepositService service;
    private final DepositProperties props;
    private final Clock clock;

    public DepositWorker(DepositRepository repo, DepositService service, DepositProperties props, Clock clock) {
        this.repo = repo;
        this.service = service;
        this.props = props;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${deposit.worker.interval:PT1M}", initialDelayString = "PT30S")
    public void tick() {
        // Sending that stopped part-way (a restart mid-send) joins the retry queue; due after its back-off.
        for (UUID id : repo.stuckUnclaimed(clock.instant().minus(props.worker().lease()), BATCH)) {
            run("resume of stuck", id, () -> service.failStuck(id));
        }
        for (UUID id : repo.claimDue(clock.instant(), props.worker().lease(), BATCH)) {
            run("retry", id, () -> service.retry(id, Actor.WORKER));
        }
        for (UUID id : repo.submittedBefore(clock.instant().minus(props.statusPollInterval()), BATCH)) {
            poll("status", id, () -> service.refresh(id, Actor.WORKER));
        }
        for (UUID id : repo.archivedToLink(clock.instant().minus(props.statusPollInterval()), BATCH)) {
            poll("vivo link", id, () -> service.linkInVivo(id, Actor.WORKER));
        }
    }

    /** Staging retention (plan 7.5) and abandoned drafts. */
    @Scheduled(fixedDelayString = "${deposit.worker.sweep-interval:PT1H}", initialDelayString = "PT2M")
    public void sweep() {
        try {
            DepositService.SweepResult r;
            do {
                r = service.sweepStaging(BATCH);
            } while (r.idleDeposits() == BATCH);
        } catch (RuntimeException e) {
            log.warn("worker staging sweep failed: {}", e.toString());
        }
        try {
            while (service.expireIdleDrafts(BATCH) == BATCH) {
                // more due
            }
        } catch (RuntimeException e) {
            log.warn("worker draft expiry failed: {}", e.toString());
        }
    }

    /**
     * A status poll or VIVO link attempt. The polling queues are ordered by when a deposit was last
     * looked at, and only {@value #BATCH} are taken per tick, so an attempt that fails in a way the
     * service did not foresee must still count as a look: otherwise the same deposits would head
     * the queue on every tick and, once there are {@value #BATCH} of them, nothing else would ever
     * be polled. The deposit comes round again after the normal interval.
     */
    private void poll(String what, UUID id, Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            log.warn("worker {} of deposit {} failed unexpectedly; it is tried again after the poll interval", what,
                    id, e);
            try {
                repo.touch(id);
            } catch (RuntimeException t) {
                log.warn("worker could not move deposit {} to the back of the {} queue: {}", id, what, t.toString());
            }
        }
    }

    private void run(String what, UUID id, Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            log.warn("worker {} of deposit {} failed: {}", what, id, e.toString());
        }
    }
}
