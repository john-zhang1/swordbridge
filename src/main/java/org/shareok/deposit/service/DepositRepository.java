package org.shareok.deposit.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.shareok.deposit.domain.DepositState;
import org.shareok.deposit.domain.PublicationRecord;
import org.shareok.deposit.metrics.DepositMeters;
import org.shareok.deposit.target.DepositHandle;
import org.shareok.deposit.target.TargetId;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persistence for deposits, their files and the audit trail. State changes are guarded updates
 * ({@code WHERE state = :from}) written in the same transaction as their audit event, so a
 * concurrent worker or a double-clicked button cannot advance a deposit twice.
 */
@Repository
public class DepositRepository {

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final DepositMeters meters;

    public DepositRepository(JdbcClient jdbc, ObjectMapper json, DepositMeters meters) {
        this.jdbc = jdbc;
        this.json = json;
        this.meters = meters;
    }

    /**
     * A guarded state change reads when the deposit entered its old state, for the time-in-state
     * metric, in the same statement: the CTE locks the row only if it is still in {@code :from}.
     */
    private static final String LOCK_OLD = """
            WITH old AS (SELECT id, state_entered_at FROM deposit WHERE id = :id AND state = :from FOR UPDATE)
            """;
    private static final String FROM_OLD = """
            FROM old WHERE d.id = old.id
            RETURNING d.target_id, old.state_entered_at""";

    private record Left(TargetId target, Instant enteredAt) {
    }

    private static Left mapLeft(ResultSet rs, int n) throws SQLException {
        return new Left(new TargetId(rs.getString("target_id")), instant(rs.getTimestamp("state_entered_at")));
    }

    // ------------------------------------------------------------------ deposits

    @Transactional
    public Deposit insert(UUID id, TargetId target, PublicationRecord record, String doi, String depositorId,
                          String depositorLogin, boolean rightsAttested, boolean metadataOnly, URI collection,
                          String actor) {
        return insert(id, target, record, doi, depositorId, depositorLogin, rightsAttested, metadataOnly, collection,
                null, actor);
    }

    /** @param fallbackFor who the deposit is really for when the designated fallback account deposits it */
    @Transactional
    public Deposit insert(UUID id, TargetId target, PublicationRecord record, String doi, String depositorId,
                          String depositorLogin, boolean rightsAttested, boolean metadataOnly, URI collection,
                          String fallbackFor, String actor) {
        try {
            jdbc.sql("""
                    INSERT INTO deposit (id, target_id, source_uri, doi, depositor_id, depositor_login, state, record,
                                         rights_attested, metadata_only, collection_iri, fallback_for)
                    VALUES (:id, :target, :source, :doi, :depositor, :login, 'DRAFT', CAST(:record AS jsonb),
                            :attested, :metadataOnly, :collection, :fallbackFor)""")
                    .param("id", id).param("target", target.value()).param("source", record.sourceUri())
                    .param("doi", doi).param("depositor", depositorId).param("login", depositorLogin)
                    .param("record", toJson(record)).param("attested", rightsAttested)
                    .param("metadataOnly", metadataOnly).param("collection", collection.toString())
                    .param("fallbackFor", fallbackFor).update();
        } catch (DuplicateKeyException e) {
            throw new DuplicateDepositException(e.getMessage().contains("deposit_active_doi")
                    ? "an active deposit of this DOI already exists on " + target
                    : "an active deposit of this publication already exists on " + target);
        }
        event(id, actor, "create", null, DepositState.DRAFT, "ok",
                fallbackFor == null ? null : "through the fallback account for " + fallbackFor);
        return get(id);
    }

    public Optional<Deposit> find(UUID id) {
        return jdbc.sql("SELECT * FROM deposit WHERE id = :id").param("id", id).query(this::mapDeposit).optional();
    }

    public Deposit get(UUID id) {
        return find(id).orElseThrow(() -> new IllegalArgumentException("no deposit " + id));
    }

    /** The existing active deposit for a publication or DOI, used to point the user at it. */
    public Optional<Deposit> findActive(TargetId target, String sourceUri, String doi) {
        return jdbc.sql("""
                SELECT * FROM deposit WHERE target_id = :target AND state NOT IN ('WITHDRAWN','REJECTED')
                  AND (source_uri = :source OR (CAST(:doi AS text) IS NOT NULL AND lower(doi) = lower(:doi)))
                LIMIT 1""")
                .param("target", target.value()).param("source", sourceUri).param("doi", doi)
                .query(this::mapDeposit).optional();
    }

    public List<Deposit> listByDepositor(String depositorId) {
        return jdbc.sql("SELECT * FROM deposit WHERE depositor_id = :d ORDER BY created_at DESC")
                .param("d", depositorId).query(this::mapDeposit).list();
    }

    /** The depositor's deposits that are (not) hidden from their list, newest change first. */
    public List<Deposit> listByDepositor(String depositorId, boolean hidden) {
        return jdbc.sql("SELECT * FROM deposit WHERE depositor_id = :d AND (hidden_at IS NOT NULL) = :h "
                        + "ORDER BY updated_at DESC")
                .param("d", depositorId).param("h", hidden).query(this::mapDeposit).list();
    }

    /** Records why the depositor may deposit this publication (authorship check), with an audit event. */
    @Transactional
    public Deposit recordAuthorization(UUID id, String basis, String actor) {
        jdbc.sql("UPDATE deposit SET authorized_as = :b WHERE id = :id").param("b", basis).param("id", id).update();
        event(id, actor, "authorize", null, null, "ok", basis);
        return get(id);
    }

    /** Hides or restores a deposit in its depositor's list; the state is untouched. */
    @Transactional
    public Deposit setHidden(UUID id, boolean hidden, String actor) {
        int n = jdbc.sql("""
                UPDATE deposit SET hidden_at = CASE WHEN :h THEN now() ELSE NULL END
                WHERE id = :id AND (hidden_at IS NOT NULL) <> :h""").param("h", hidden).param("id", id).update();
        if (n == 1) {
            event(id, actor, hidden ? "hide from list" : "restore to list", null, null, "ok", null);
        }
        return get(id);
    }

    @Transactional
    public Deposit updateRecord(UUID id, PublicationRecord record, String doi, boolean rightsAttested,
                                boolean metadataOnly, String actor) {
        int n;
        try {
            n = jdbc.sql("""
                    UPDATE deposit SET record = CAST(:record AS jsonb), source_uri = :source, doi = :doi,
                           rights_attested = :attested, metadata_only = :metadataOnly,
                           state = 'DRAFT', updated_at = now(),
                           state_entered_at = CASE WHEN state = 'DRAFT' THEN state_entered_at ELSE now() END
                    WHERE id = :id AND state IN ('DRAFT','VALIDATED')""")
                    .param("record", toJson(record)).param("source", record.sourceUri()).param("doi", doi)
                    .param("attested", rightsAttested).param("metadataOnly", metadataOnly).param("id", id).update();
        } catch (DuplicateKeyException e) {
            throw new DuplicateDepositException("an active deposit of this DOI or publication already exists");
        }
        if (n == 0) {
            throw new ConcurrentChangeException("deposit " + id + " can no longer be edited");
        }
        event(id, actor, "edit metadata", null, DepositState.DRAFT, "ok", null);
        return get(id);
    }

    /**
     * Moves a deposit {@code from} -> {@code to}, failing if someone else moved it first. Clears the
     * error fields and retry schedule unless the target state is a failure.
     */
    @Transactional
    public Deposit transition(UUID id, DepositState from, DepositState to, String actor, String action, String detail) {
        if (!from.canMoveTo(to)) {
            throw new org.shareok.deposit.domain.IllegalTransitionException(from, to);
        }
        boolean failure = to == DepositState.FAILED_RETRYABLE || to == DepositState.FAILED_PERMANENT;
        // Resuming a failed deposit keeps its attempt count and last error, so the retry budget
        // (deposit.max-attempts) is spent across resumes; only a step that succeeds resets them.
        boolean resume = from == DepositState.FAILED_RETRYABLE || from == DepositState.FAILED_PERMANENT;
        boolean keep = failure || resume;
        Optional<Left> left = jdbc.sql(LOCK_OLD + """
                UPDATE deposit d SET state = :to, updated_at = now(), state_entered_at = now(),
                       last_good_state = CASE WHEN :failure THEN COALESCE(last_good_state, :from) ELSE NULL END,
                       attempts = CASE WHEN :keep THEN attempts ELSE 0 END,
                       next_attempt_at = CASE WHEN :failure THEN next_attempt_at ELSE NULL END,
                       last_error_class = CASE WHEN :keep THEN last_error_class ELSE NULL END,
                       last_error = CASE WHEN :keep THEN last_error ELSE NULL END
                """ + FROM_OLD)
                .param("to", to.name()).param("from", from.name()).param("failure", failure).param("keep", keep)
                .param("id", id).query(DepositRepository::mapLeft).optional();
        if (left.isEmpty()) {
            throw new ConcurrentChangeException("deposit " + id + " is no longer " + from);
        }
        meters.leftState(left.get().target(), from, to, left.get().enteredAt(), Instant.now());
        event(id, actor, action, from, to, "ok", detail);
        return get(id);
    }

    /** Records a failed step: moves to FAILED_RETRYABLE/FAILED_PERMANENT and schedules the retry. */
    @Transactional
    public Deposit fail(UUID id, DepositState from, DepositState to, String errorClass, String error,
                        Instant nextAttemptAt, String actor, String action) {
        Optional<Left> left = jdbc.sql(LOCK_OLD + """
                UPDATE deposit d SET state = :to, updated_at = now(), state_entered_at = now(),
                       last_good_state = CASE WHEN d.state IN ('FAILED_RETRYABLE','FAILED_PERMANENT')
                                              THEN d.last_good_state ELSE d.state END,
                       attempts = d.attempts + 1, next_attempt_at = :next,
                       last_error_class = :errorClass, last_error = :error
                """ + FROM_OLD)
                .param("to", to.name()).param("next", ts(nextAttemptAt)).param("errorClass", errorClass)
                .param("error", truncate(error, 1000)).param("id", id).param("from", from.name())
                .query(DepositRepository::mapLeft).optional();
        if (left.isEmpty()) {
            throw new ConcurrentChangeException("deposit " + id + " is no longer " + from);
        }
        meters.leftState(left.get().target(), from, to, left.get().enteredAt(), Instant.now());
        meters.failure(left.get().target(), errorClass, to == DepositState.FAILED_PERMANENT);
        event(id, actor, action, from, to, "failed", errorClass + ": " + truncate(error, 500));
        return get(id);
    }

    /** Persists the receipt IRIs immediately after the entry is created. */
    @Transactional
    public Deposit recordEntry(UUID id, DepositHandle h, String actor) {
        return recordEntry(id, h, actor, "create entry");
    }

    @Transactional
    public Deposit recordEntry(UUID id, DepositHandle h, String actor, String action) {
        Optional<Left> left = jdbc.sql("""
                WITH old AS (SELECT id, state_entered_at FROM deposit
                             WHERE id = :id AND state = 'VALIDATED' AND edit_iri IS NULL FOR UPDATE)
                UPDATE deposit d SET edit_iri = :edit, edit_media_iri = :em, statement_iri = :st,
                       state = 'ENTRY_CREATED', updated_at = now(), state_entered_at = now(), attempts = 0,
                       next_attempt_at = NULL, last_error_class = NULL, last_error = NULL, last_good_state = NULL
                """ + FROM_OLD)
                .param("edit", h.editIri().toString()).param("em", h.editMediaIri().toString())
                .param("st", h.statementIri().toString()).param("id", id).query(DepositRepository::mapLeft).optional();
        left.ifPresent(l -> meters.leftState(l.target(), DepositState.VALIDATED, DepositState.ENTRY_CREATED,
                l.enteredAt(), Instant.now()));
        if (left.isEmpty()) {
            throw new ConcurrentChangeException("deposit " + id + " already has an entry or is not VALIDATED");
        }
        event(id, actor, action, DepositState.VALIDATED, DepositState.ENTRY_CREATED, "ok",
                "edit-iri " + h.editIri());
        return get(id);
    }

    // ------------------------------------------------------------------ one sender at a time

    /**
     * Claims a deposit's send steps for {@code lease}: only the holder may call the repository for
     * it. Empty if someone else holds an unexpired claim. A holder that dies simply lets the lease
     * run out.
     */
    public Optional<UUID> claimSending(UUID id, java.time.Duration lease) {
        UUID claim = UUID.randomUUID();
        int n = jdbc.sql("""
                UPDATE deposit SET sending_claim = :claim, sending_until = now() + make_interval(secs => :secs)
                WHERE id = :id AND (sending_until IS NULL OR sending_until < now())""")
                .param("claim", claim).param("secs", (double) lease.toSeconds()).param("id", id).update();
        return n == 1 ? Optional.of(claim) : Optional.empty();
    }

    /** Extends a claim before the next repository call; false if it was lost (expired and taken over). */
    public boolean renewSending(UUID id, UUID claim, java.time.Duration lease) {
        return jdbc.sql("""
                UPDATE deposit SET sending_until = now() + make_interval(secs => :secs)
                WHERE id = :id AND sending_claim = :claim""")
                .param("secs", (double) lease.toSeconds()).param("id", id).param("claim", claim).update() == 1;
    }

    public void releaseSending(UUID id, UUID claim) {
        jdbc.sql("UPDATE deposit SET sending_claim = NULL, sending_until = NULL WHERE id = :id AND sending_claim = :claim")
                .param("id", id).param("claim", claim).update();
    }

    /**
     * Notes that the entry is about to be created in the repository.
     *
     * @return true if an earlier attempt already got this far: its item may exist, so look before creating
     */
    public boolean markEntryAttempt(UUID id) {
        return jdbc.sql("""
                WITH old AS (SELECT id, entry_attempted_at FROM deposit WHERE id = :id FOR UPDATE)
                UPDATE deposit d SET entry_attempted_at = now() FROM old WHERE d.id = old.id
                RETURNING old.entry_attempted_at IS NOT NULL""").param("id", id).query(Boolean.class).single();
    }

    /** Moves a draft to another collection (one the depositor may submit to; checked by the caller). */
    @Transactional
    public Deposit updateCollection(UUID id, URI collection, String actor) {
        int n = jdbc.sql("""
                UPDATE deposit SET collection_iri = :c, updated_at = now()
                WHERE id = :id AND state IN ('DRAFT','VALIDATED') AND collection_iri <> :c""")
                .param("c", collection.toString()).param("id", id).update();
        if (n == 1) {
            event(id, actor, "choose collection", null, null, "ok", collection.toString());
        }
        return get(id);
    }

    /** True if any deposit of this target already owns this Edit-IRI. */
    public boolean editIriKnown(TargetId target, String editIri) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM deposit WHERE target_id = :t AND edit_iri = :e)")
                .param("t", target.value()).param("e", editIri).query(Boolean.class).single();
    }

    @Transactional
    public Deposit recordArchived(UUID id, String identifier, String actor) {
        Optional<Left> left = jdbc.sql("""
                WITH old AS (SELECT id, state_entered_at FROM deposit WHERE id = :id AND state = 'SUBMITTED' FOR UPDATE)
                UPDATE deposit d SET state = 'ARCHIVED', remote_identifier = :ident, updated_at = now(),
                       state_entered_at = now()
                """ + FROM_OLD).param("ident", identifier).param("id", id).query(DepositRepository::mapLeft).optional();
        if (left.isEmpty()) {
            throw new ConcurrentChangeException("deposit " + id + " is no longer SUBMITTED");
        }
        meters.leftState(left.get().target(), DepositState.SUBMITTED, DepositState.ARCHIVED, left.get().enteredAt(),
                Instant.now());
        event(id, actor, "archived", DepositState.SUBMITTED, DepositState.ARCHIVED, "ok", identifier);
        return get(id);
    }

    /**
     * Claims due retries by pushing their {@code next_attempt_at} out by {@code lease} in the same
     * statement (SKIP LOCKED inside one UPDATE), so parallel workers never take the same deposit and
     * a worker that dies mid-retry only delays it by the lease.
     */
    public List<UUID> claimDue(Instant now, java.time.Duration lease, int limit) {
        return jdbc.sql("""
                UPDATE deposit SET next_attempt_at = :leaseUntil
                WHERE id IN (SELECT id FROM deposit WHERE state = 'FAILED_RETRYABLE' AND next_attempt_at <= :now
                               AND target_id NOT IN (SELECT target_id FROM target_pause)
                             ORDER BY next_attempt_at LIMIT :limit FOR UPDATE SKIP LOCKED)
                RETURNING id""")
                .param("now", ts(now)).param("leaseUntil", ts(now.plus(lease))).param("limit", limit)
                .query(UUID.class).list();
    }

    public List<UUID> submittedBefore(Instant cutoff, int limit) {
        return jdbc.sql("""
                SELECT id FROM deposit WHERE state = 'SUBMITTED' AND updated_at <= :cutoff
                  AND target_id NOT IN (SELECT target_id FROM target_pause)
                ORDER BY updated_at LIMIT :limit""").param("cutoff", ts(cutoff)).param("limit", limit)
                .query(UUID.class).list();
    }

    /** ARCHIVED deposits still to be linked from VIVO (not skipped), least recently tried first. */
    public List<UUID> archivedToLink(Instant cutoff, int limit) {
        return jdbc.sql("""
                SELECT id FROM deposit WHERE state = 'ARCHIVED' AND link_skipped_reason IS NULL
                  AND updated_at <= :cutoff ORDER BY updated_at LIMIT :limit""")
                .param("cutoff", ts(cutoff)).param("limit", limit).query(UUID.class).list();
    }

    /** Records that this deposit will not be linked from VIVO, and why; it is not tried again. */
    @Transactional
    public void markLinkSkipped(UUID id, String reason, String actor) {
        jdbc.sql("UPDATE deposit SET link_skipped_reason = :r, updated_at = now() WHERE id = :id")
                .param("r", truncate(reason, 500)).param("id", id).update();
        event(id, actor, "link in VIVO", null, null, "skipped", reason);
    }

    // ------------------------------------------------------------------ abandoned drafts

    /**
     * Withdraws drafts with no activity (a change or an upload) since {@code idleSince}. Drafts whose
     * entry was ever attempted are left to the send-recovery paths. The conditions are checked again
     * on the locked row, so a draft being edited this moment is left alone. Releases the publication
     * and DOI; the caller deletes the staged files.
     */
    @Transactional
    public List<UUID> withdrawIdleDrafts(Instant idleSince, int limit, String actor, String idleFor) {
        record Gone(UUID id, TargetId target, DepositState from, Instant enteredAt) {
        }
        List<Gone> gone = jdbc.sql("""
                WITH old AS (
                    SELECT d.id, d.state, d.state_entered_at FROM deposit d
                    WHERE d.state IN ('DRAFT', 'VALIDATED') AND d.entry_attempted_at IS NULL AND d.updated_at < :idle
                      AND NOT EXISTS (SELECT 1 FROM deposit_file f WHERE f.deposit_id = d.id AND f.created_at >= :idle)
                    ORDER BY d.updated_at LIMIT :limit FOR UPDATE OF d SKIP LOCKED)
                UPDATE deposit d SET state = 'WITHDRAWN', updated_at = now(), state_entered_at = now()
                FROM old WHERE d.id = old.id
                RETURNING d.id, d.target_id, old.state AS was, old.state_entered_at""")
                .param("idle", ts(idleSince)).param("limit", limit)
                .query((rs, n) -> new Gone(rs.getObject("id", UUID.class), new TargetId(rs.getString("target_id")),
                        DepositState.valueOf(rs.getString("was")), instant(rs.getTimestamp("state_entered_at")))).list();
        for (Gone g : gone) {
            meters.leftState(g.target(), g.from(), DepositState.WITHDRAWN, g.enteredAt(), Instant.now());
            event(g.id(), actor, "expire draft", g.from(), DepositState.WITHDRAWN, "ok", "no activity for " + idleFor);
        }
        return gone.stream().map(Gone::id).toList();
    }

    // ------------------------------------------------------------------ confirming a rejection

    /** What a status poll that saw a rejection found recorded. */
    public record RejectionSighting(boolean first, boolean confirmed) {
    }

    /**
     * Records that a status poll saw the deposit rejected ({@code seenAs}: IN_PROGRESS or GONE).
     * The first sighting, or one of a different kind, only starts the clock; a later sighting of
     * the same kind at least {@code confirmAfter} after the first confirms it. Counts as a poll
     * (bumps updated_at), so the worker comes back after its normal interval.
     */
    @Transactional
    public RejectionSighting noteRejectionSeen(UUID id, String seenAs, java.time.Duration confirmAfter, String actor) {
        RejectionSighting s = jdbc.sql("""
                WITH old AS (SELECT id, rejection_seen_at, rejection_seen_as FROM deposit
                             WHERE id = :id AND state = 'SUBMITTED' FOR UPDATE)
                UPDATE deposit d SET rejection_seen_as = :as, updated_at = now(),
                       rejection_seen_at = CASE WHEN old.rejection_seen_as = :as THEN old.rejection_seen_at ELSE now() END
                FROM old WHERE d.id = old.id
                RETURNING old.rejection_seen_as IS DISTINCT FROM :as AS first,
                          COALESCE(old.rejection_seen_as = :as
                                   AND old.rejection_seen_at <= now() - make_interval(secs => :secs), false) AS confirmed""")
                .param("id", id).param("as", seenAs).param("secs", (double) confirmAfter.toSeconds())
                .query((rs, n) -> new RejectionSighting(rs.getBoolean("first"), rs.getBoolean("confirmed"))).optional()
                .orElseThrow(() -> new ConcurrentChangeException("deposit " + id + " is no longer SUBMITTED"));
        if (s.first()) {
            event(id, actor, "rejection seen", null, null, "unconfirmed", "the repository reports it as "
                    + seenAs + "; rejected only if it still does after " + confirmAfter);
        }
        return s;
    }

    /** The repository reports the item in review (or otherwise not rejected): any sighting is void. A poll. */
    @Transactional
    public void clearRejectionSeen(UUID id, String actor) {
        int n = jdbc.sql("""
                UPDATE deposit SET rejection_seen_at = NULL, rejection_seen_as = NULL
                WHERE id = :id AND rejection_seen_as IS NOT NULL""").param("id", id).update();
        if (n == 1) {
            event(id, actor, "rejection seen", null, null, "not confirmed", "the repository has the item again");
        }
        touch(id);
    }

    /**
     * Staff put a REJECTED deposit back in review (it was rejected wrongly). It takes its publication
     * and DOI slot again, and returns to its depositor's list.
     *
     * @throws DuplicateDepositException if another active deposit has taken the slot meanwhile
     */
    @Transactional
    public Deposit reopenRejected(UUID id, String actor, String detail) {
        Optional<Left> left;
        try {
            left = jdbc.sql(LOCK_OLD + """
                    UPDATE deposit d SET state = 'SUBMITTED', updated_at = now(), state_entered_at = now(),
                           rejection_seen_at = NULL, rejection_seen_as = NULL, hidden_at = NULL
                    """ + FROM_OLD).param("id", id).param("from", DepositState.REJECTED.name())
                    .query(DepositRepository::mapLeft).optional();
        } catch (DuplicateKeyException e) {
            throw new DuplicateDepositException("another active deposit of this publication or DOI exists now; "
                    + "withdraw that one first");
        }
        if (left.isEmpty()) {
            throw new ConcurrentChangeException("deposit " + id + " is no longer REJECTED");
        }
        meters.leftState(left.get().target(), DepositState.REJECTED, DepositState.SUBMITTED, left.get().enteredAt(),
                Instant.now());
        event(id, actor, "put back in review", DepositState.REJECTED, DepositState.SUBMITTED, "ok", detail);
        return get(id);
    }

    /** Polling a SUBMITTED deposit that has not changed still bumps updated_at, to rotate the queue. */
    public void touch(UUID id) {
        jdbc.sql("UPDATE deposit SET updated_at = now() WHERE id = :id").param("id", id).update();
    }

    // ------------------------------------------------------------------ target pause

    /** A paused repository connection. */
    public record TargetPause(TargetId targetId, String reason, Instant pausedAt) {
    }

    /**
     * Pauses deposits to a target (automatically on a CONFIGURATION error, or by staff). Only the
     * call that starts a pause is audited; while paused it does nothing.
     *
     * @return true if this started the pause
     */
    @Transactional
    public boolean pauseTarget(TargetId target, String reason, String actor) {
        int n = jdbc.sql("""
                INSERT INTO target_pause (target_id, reason) VALUES (:t, :r)
                ON CONFLICT (target_id) DO NOTHING""").param("t", target.value()).param("r", truncate(reason, 500))
                .update();
        if (n == 1) {
            meters.paused(target, reason != null && reason.startsWith("paused by staff"));
            targetEvent(target, actor, "pause", "ok", reason);
        }
        return n == 1;
    }

    public Optional<String> pauseReason(TargetId target) {
        return jdbc.sql("SELECT reason FROM target_pause WHERE target_id = :t").param("t", target.value())
                .query(String.class).optional();
    }

    public List<TargetPause> pauses() {
        return jdbc.sql("SELECT target_id, reason, paused_at FROM target_pause ORDER BY paused_at")
                .query((rs, n) -> new TargetPause(new TargetId(rs.getString("target_id")), rs.getString("reason"),
                        instant(rs.getTimestamp("paused_at")))).list();
    }

    /**
     * Lifts a pause and makes the target's waiting retries due now, so they don't sit out the rest of
     * their back-off.
     *
     * @return true if the target was paused
     */
    @Transactional
    public boolean resumeTarget(TargetId target, String actor) {
        String reason = pauseReason(target).orElse(null);
        int n = jdbc.sql("DELETE FROM target_pause WHERE target_id = :t").param("t", target.value()).update();
        if (n == 0) {
            return false;
        }
        int due = jdbc.sql("""
                UPDATE deposit SET next_attempt_at = now()
                WHERE target_id = :t AND state = 'FAILED_RETRYABLE' AND next_attempt_at > now()""")
                .param("t", target.value()).update();
        targetEvent(target, actor, "resume", "ok", "was paused: " + reason + "; " + due + " waiting retries due now");
        return true;
    }

    // ------------------------------------------------------------------ files

    public void insertFile(DepositFile f) {
        try {
            jdbc.sql("""
                    INSERT INTO deposit_file (id, deposit_id, filename, content_type, size_bytes, md5, storage_key)
                    VALUES (:id, :deposit, :name, :type, :size, :md5, :key)""")
                    .param("id", f.id()).param("deposit", f.depositId()).param("name", f.filename())
                    .param("type", f.contentType()).param("size", f.sizeBytes()).param("md5", f.md5())
                    .param("key", f.storageKey()).update();
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("this deposit already has a file named " + f.filename());
        }
    }

    public List<DepositFile> files(UUID depositId) {
        return jdbc.sql("SELECT * FROM deposit_file WHERE deposit_id = :d ORDER BY created_at, filename")
                .param("d", depositId).query(this::mapFile).list();
    }

    public Optional<DepositFile> file(UUID depositId, UUID fileId) {
        return jdbc.sql("SELECT * FROM deposit_file WHERE deposit_id = :d AND id = :f")
                .param("d", depositId).param("f", fileId).query(this::mapFile).optional();
    }

    public void deleteFile(UUID fileId) {
        jdbc.sql("DELETE FROM deposit_file WHERE id = :f").param("f", fileId).update();
    }

    /** One staged file deleted by the retention sweep. */
    public record ExpiredFile(UUID depositId, String storageKey, String filename) {
    }

    /**
     * Retention (plan 7.5): deletes the file rows of editable deposits (DRAFT, VALIDATED) with no
     * activity since {@code cutoff}, marks them {@code files_expired_at} and moves VALIDATED back to
     * DRAFT (what was validated is gone). Activity is the last deposit change or upload. Returns the
     * rows deleted; the caller removes the bytes once this has committed.
     *
     * <p>The deposit rows are locked (SKIP LOCKED), and PostgreSQL re-checks the conditions on a row
     * that changed while it waited, so a draft being edited or submitted right now is left alone. An
     * upload committed after this statement's snapshot has a newer {@code created_at} and is kept.
     */
    @Transactional
    public List<ExpiredFile> expireIdleFiles(Instant cutoff, int limit, String actor, String why) {
        List<ExpiredFile> gone = jdbc.sql("""
                WITH idle AS (
                    SELECT d.id FROM deposit d
                    WHERE d.state IN ('DRAFT', 'VALIDATED') AND d.updated_at < :cutoff
                      AND EXISTS (SELECT 1 FROM deposit_file f WHERE f.deposit_id = d.id)
                      AND NOT EXISTS (SELECT 1 FROM deposit_file f WHERE f.deposit_id = d.id
                                        AND f.created_at >= :cutoff)
                    ORDER BY d.updated_at LIMIT :limit
                    FOR UPDATE OF d SKIP LOCKED)
                DELETE FROM deposit_file f USING idle
                WHERE f.deposit_id = idle.id AND f.created_at < :cutoff
                RETURNING f.deposit_id, f.storage_key, f.filename""")
                .param("cutoff", ts(cutoff)).param("limit", limit)
                .query((rs, n) -> new ExpiredFile(rs.getObject("deposit_id", UUID.class),
                        rs.getString("storage_key"), rs.getString("filename")))
                .list();
        Map<UUID, List<String>> names = new LinkedHashMap<>();
        gone.forEach(f -> names.computeIfAbsent(f.depositId(), k -> new ArrayList<>()).add(f.filename()));
        names.forEach((id, files) -> {
            // The row is still locked by this transaction, so nothing else changed it meanwhile.
            DepositState was = DepositState.valueOf(jdbc.sql("SELECT state FROM deposit WHERE id = :id")
                    .param("id", id).query(String.class).single());
            jdbc.sql("""
                    UPDATE deposit SET files_expired_at = now(), state = 'DRAFT',
                           updated_at = CASE WHEN state = 'VALIDATED' THEN now() ELSE updated_at END,
                           state_entered_at = CASE WHEN state = 'VALIDATED' THEN now() ELSE state_entered_at END
                    WHERE id = :id""").param("id", id).update();
            boolean moved = was != DepositState.DRAFT;
            event(id, actor, "expire files", moved ? was : null, moved ? DepositState.DRAFT : null, "ok",
                    files.size() + " file(s) deleted " + why + ": " + String.join(", ", files));
        });
        return gone;
    }

    /** An upload after expiry: the "your files were deleted" notice is no longer needed. */
    public void clearFilesExpired(UUID depositId) {
        jdbc.sql("UPDATE deposit SET files_expired_at = NULL WHERE id = :id AND files_expired_at IS NOT NULL")
                .param("id", depositId).update();
    }

    /** Storage keys the database still refers to for a deposit. */
    public Set<String> storageKeys(UUID depositId) {
        return Set.copyOf(jdbc.sql("SELECT storage_key FROM deposit_file WHERE deposit_id = :d")
                .param("d", depositId).query(String.class).list());
    }

    public void markFileSent(UUID fileId) {
        jdbc.sql("UPDATE deposit_file SET sent_at = now() WHERE id = :f AND sent_at IS NULL").param("f", fileId)
                .update();
    }

    public int bumpFileAttempts(UUID fileId) {
        return jdbc.sql("UPDATE deposit_file SET send_attempts = send_attempts + 1 WHERE id = :f RETURNING send_attempts")
                .param("f", fileId).query(Integer.class).single();
    }

    // ------------------------------------------------------------------ audit

    public void event(UUID depositId, String actor, String action, DepositState from, DepositState to, String outcome,
                      String detail) {
        jdbc.sql("""
                INSERT INTO deposit_event (deposit_id, request_id, actor, action, from_state, to_state, outcome, detail)
                VALUES (:d, :req, :actor, :action, :from, :to, :outcome, :detail)""")
                .param("d", depositId).param("req", MDC.get("requestId")).param("actor", actor)
                .param("action", action).param("from", from == null ? null : from.name())
                .param("to", to == null ? null : to.name()).param("outcome", outcome)
                .param("detail", truncate(detail, 1000)).update();
    }

    /** An audit event about a whole target (pause, resume); deposit_id is NULL. */
    public void targetEvent(TargetId target, String actor, String action, String outcome, String detail) {
        jdbc.sql("""
                INSERT INTO deposit_event (target_id, request_id, actor, action, outcome, detail)
                VALUES (:t, :req, :actor, :action, :outcome, :detail)""")
                .param("t", target.value()).param("req", MDC.get("requestId")).param("actor", actor)
                .param("action", action).param("outcome", outcome).param("detail", truncate(detail, 1000)).update();
    }

    /** One audit event, for the staff history views. */
    public record Event(long id, Instant at, String actor, String action, String fromState, String toState,
                        String outcome, String detail) {
    }

    /** A deposit's history, oldest first. */
    public List<Event> events(UUID depositId) {
        return jdbc.sql("SELECT * FROM deposit_event WHERE deposit_id = :d ORDER BY id").param("d", depositId)
                .query(DepositRepository::mapEvent).list();
    }

    /** A target's pause/resume history, newest first. */
    public List<Event> targetEvents(TargetId target, int limit) {
        return jdbc.sql("""
                SELECT * FROM deposit_event WHERE target_id = :t AND deposit_id IS NULL ORDER BY id DESC LIMIT :n""")
                .param("t", target.value()).param("n", limit).query(DepositRepository::mapEvent).list();
    }

    private static Event mapEvent(ResultSet rs, int n) throws SQLException {
        return new Event(rs.getLong("id"), instant(rs.getTimestamp("created_at")), rs.getString("actor"),
                rs.getString("action"), rs.getString("from_state"), rs.getString("to_state"), rs.getString("outcome"),
                rs.getString("detail"));
    }

    // ------------------------------------------------------------------ operations overview

    public record StateCount(TargetId target, DepositState state, int count) {
    }

    public List<StateCount> countsByState() {
        return jdbc.sql("SELECT target_id, state, count(*) AS n FROM deposit GROUP BY target_id, state ORDER BY 1, 2")
                .query((rs, n) -> new StateCount(new TargetId(rs.getString("target_id")),
                        DepositState.valueOf(rs.getString("state")), rs.getInt("n"))).list();
    }

    /** Deposits in these states, least recently changed first. */
    public List<Deposit> inStates(Set<DepositState> states, int limit) {
        return jdbc.sql("SELECT * FROM deposit WHERE state IN (:s) ORDER BY updated_at LIMIT :n")
                .param("s", states.stream().map(Enum::name).toList()).param("n", limit)
                .query(this::mapDeposit).list();
    }

    /**
     * Part-way through sending (ENTRY_CREATED, FILES_SENT) and untouched since {@code cutoff}: a
     * step that neither finished nor failed, e.g. the service stopped mid-send.
     */
    public List<Deposit> stuck(Instant cutoff, int limit) {
        return jdbc.sql("""
                SELECT * FROM deposit WHERE state IN ('ENTRY_CREATED','FILES_SENT') AND updated_at <= :c
                ORDER BY updated_at LIMIT :n""").param("c", ts(cutoff)).param("n", limit)
                .query(this::mapDeposit).list();
    }

    /**
     * Deposits whose sending stopped without finishing or failing, and that nobody is sending now:
     * part-way (ENTRY_CREATED, FILES_SENT), or VALIDATED with an entry already attempted, with no
     * live claim and unchanged since {@code cutoff}. A sender at work always holds the claim, so
     * these were left behind by a stopped service or by an error that recorded nothing.
     */
    public List<UUID> stuckUnclaimed(Instant cutoff, int limit) {
        return jdbc.sql("""
                SELECT id FROM deposit
                WHERE (state IN ('ENTRY_CREATED','FILES_SENT') OR (state = 'VALIDATED' AND entry_attempted_at IS NOT NULL))
                  AND (sending_until IS NULL OR sending_until < now()) AND updated_at <= :c
                ORDER BY updated_at LIMIT :n""").param("c", ts(cutoff)).param("n", limit).query(UUID.class).list();
    }

    public List<String> eventSummaries(UUID depositId) {
        return jdbc.sql("""
                SELECT action || ': ' || coalesce(from_state,'-') || ' -> ' || coalesce(to_state,'-') || ' ' || outcome
                FROM deposit_event WHERE deposit_id = :d ORDER BY id""").param("d", depositId).query(String.class).list();
    }

    // ------------------------------------------------------------------ mapping

    private Deposit mapDeposit(ResultSet rs, int row) throws SQLException {
        String edit = rs.getString("edit_iri");
        DepositHandle handle = edit == null ? null : new DepositHandle(URI.create(edit),
                URI.create(rs.getString("edit_media_iri")), URI.create(rs.getString("statement_iri")));
        String lastGood = rs.getString("last_good_state");
        return new Deposit(
                rs.getObject("id", UUID.class), new TargetId(rs.getString("target_id")), rs.getString("source_uri"),
                rs.getString("doi"), rs.getString("depositor_id"), rs.getString("depositor_login"),
                DepositState.valueOf(rs.getString("state")), lastGood == null ? null : DepositState.valueOf(lastGood),
                fromJson(rs.getString("record")), rs.getBoolean("rights_attested"), rs.getBoolean("metadata_only"),
                URI.create(rs.getString("collection_iri")), handle, rs.getString("remote_identifier"),
                rs.getInt("attempts"), instant(rs.getTimestamp("next_attempt_at")), rs.getString("last_error_class"),
                rs.getString("last_error"), instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")), instant(rs.getTimestamp("hidden_at")),
                rs.getString("fallback_for"), instant(rs.getTimestamp("files_expired_at")),
                rs.getString("authorized_as"));
    }

    private DepositFile mapFile(ResultSet rs, int row) throws SQLException {
        return new DepositFile(rs.getObject("id", UUID.class), rs.getObject("deposit_id", UUID.class),
                rs.getString("filename"), rs.getString("content_type"), rs.getLong("size_bytes"), rs.getString("md5"),
                rs.getString("storage_key"), rs.getInt("send_attempts"), instant(rs.getTimestamp("sent_at")));
    }

    private String toJson(PublicationRecord r) {
        try {
            return json.writeValueAsString(r);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private PublicationRecord fromJson(String s) {
        try {
            return json.readValue(s, PublicationRecord.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
