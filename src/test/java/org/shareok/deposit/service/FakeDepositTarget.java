package org.shareok.deposit.service;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.shareok.deposit.target.DepositHandle;
import org.shareok.deposit.target.DepositRecovery;
import org.shareok.deposit.target.DepositRequest;
import org.shareok.deposit.target.DepositStatus;
import org.shareok.deposit.target.DepositStatus.RemoteState;
import org.shareok.deposit.target.DepositTarget;
import org.shareok.deposit.target.DepositTargetException;
import org.shareok.deposit.target.DoiLookup;
import org.shareok.deposit.target.ErrorClass;
import org.shareok.deposit.target.ServiceDescription;
import org.shareok.deposit.target.StagedFile;
import org.shareok.deposit.target.TargetId;

/** Programmable in-memory repository for orchestration tests. */
public class FakeDepositTarget implements DepositTarget, DoiLookup, DepositRecovery {

    public enum Op { CREATE, ADD_FILE, COMPLETE, STATUS, WITHDRAW, DOI, RECOVER }

    /** An item the fake repository holds: what createDeposit made (or what a test planted). */
    record Created(DepositHandle handle, URI collection, String source) {
    }

    final List<Created> created = Collections.synchronizedList(new ArrayList<>());
    /**
     * Per-depositor answers for describeFor: a login mapped to its collections; mapped to null =
     * "no such account". Unmapped logins may deposit to the default collection.
     */
    final Map<String, List<URI>> depositorCollections = new java.util.concurrent.ConcurrentHashMap<>();
    final java.util.Set<String> unknownDepositors = java.util.concurrent.ConcurrentHashMap.newKeySet();
    final Map<String, ExistingItem> archivedDois = new java.util.concurrent.ConcurrentHashMap<>();
    /** Depositor login -> DOI key -> one of their own items (workspace, review, restricted). */
    final Map<String, Map<String, ExistingItem>> depositorDois = new java.util.concurrent.ConcurrentHashMap<>();
    /** Each depositor DOI check: "login collections ignore". Not in {@link #calls}. */
    final List<String> depositorDoiChecks = new java.util.concurrent.CopyOnWriteArrayList<>();
    volatile boolean failDepositorDoiCheck;
    /** Whether each depositor DOI check had to be exhaustive (the one before sending). */
    final List<Boolean> depositorDoiChecksExhaustive = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** The exhaustive check cannot be completed (the lenient one still answers). */
    volatile boolean tooManyToCheck;

    /** A scripted failure; {@code landedAnyway} makes the call take effect before failing (ambiguous). */
    record Failure(ErrorClass errorClass, boolean landedAnyway) {
    }

    final List<String> calls = Collections.synchronizedList(new ArrayList<>());
    final List<String> files = Collections.synchronizedList(new ArrayList<>());
    final Map<Op, Deque<Failure>> failures = new EnumMap<>(Op.class);
    volatile RemoteState state = RemoteState.IN_PROGRESS;
    volatile String identifier;
    volatile DepositRequest lastRequest;
    /** Thrown once by the next create, after the item exists: an answer that arrived but was lost. */
    volatile RuntimeException crashAfterCreate;
    /** Deposits (by Statement IRI) whose status call fails with an error the service does not classify. */
    final java.util.Set<URI> crashingStatements = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The calls so far, for tests in other packages. */
    public List<String> callsView() {
        return List.copyOf(calls);
    }

    void reset() {
        depositorCollections.clear();
        unknownDepositors.clear();
        created.clear();
        archivedDois.clear();
        depositorDois.clear();
        depositorDoiChecks.clear();
        failDepositorDoiCheck = false;
        depositorDoiChecksExhaustive.clear();
        tooManyToCheck = false;
        calls.clear();
        files.clear();
        failures.clear();
        state = RemoteState.IN_PROGRESS;
        identifier = null;
        lastRequest = null;
        crashAfterCreate = null;
        crashingStatements.clear();
    }

    void failNext(Op op, ErrorClass ec, boolean landedAnyway) {
        failures.computeIfAbsent(op, k -> new ArrayDeque<>()).add(new Failure(ec, landedAnyway));
    }

    private void call(Op op, Runnable effect) {
        calls.add(op.name());
        Deque<Failure> q = failures.get(op);
        Failure f = q == null ? null : q.poll();
        if (f == null || f.landedAnyway()) {
            effect.run();
        }
        if (f != null) {
            throw new DepositTargetException(f.errorClass(), f.errorClass() == ErrorClass.AMBIGUOUS ? 500 : 0,
                    "scripted " + f.errorClass());
        }
    }

    @Override
    public TargetId id() {
        return new TargetId("fake-target");
    }

    @Override
    public ServiceDescription describe() {
        return new ServiceDescription(List.of(new ServiceDescription.CollectionInfo(
                URI.create("http://fake.invalid/col/1"), "Fake", Set.of(), true)));
    }

    @Override
    public java.util.Optional<ServiceDescription> describeFor(String onBehalfOf) {
        if (unknownDepositors.contains(onBehalfOf)) {
            return java.util.Optional.empty();
        }
        List<URI> cols = depositorCollections.get(onBehalfOf);
        if (cols == null) {
            return java.util.Optional.of(describe());
        }
        return java.util.Optional.of(new ServiceDescription(cols.stream().map(u -> new ServiceDescription.CollectionInfo(
                u, "Collection " + u.getPath().replaceAll(".*/", ""), Set.of(), true)).toList()));
    }

    @Override
    public DepositHandle createDeposit(DepositRequest request) {
        lastRequest = request;
        String id = UUID.randomUUID().toString();
        DepositHandle h = new DepositHandle(URI.create("http://fake.invalid/edit/" + id),
                URI.create("http://fake.invalid/em/" + id), URI.create("http://fake.invalid/st/" + id + ".rdf"));
        call(Op.CREATE, () -> {
            state = RemoteState.IN_PROGRESS;
            created.add(new Created(h, request.collection(), request.metadata().first("source")));
        });
        RuntimeException crash = crashAfterCreate;
        if (crash != null) {
            crashAfterCreate = null;
            throw crash;
        }
        return h;
    }

    @Override
    public void addFile(DepositHandle handle, StagedFile file, String onBehalfOf) {
        call(Op.ADD_FILE, () -> files.add(file.filename()));
    }

    @Override
    public void complete(DepositHandle handle, String onBehalfOf) {
        call(Op.COMPLETE, () -> state = RemoteState.IN_REVIEW);
    }

    @Override
    public DepositStatus status(DepositHandle handle, String onBehalfOf) {
        calls.add(Op.STATUS.name());
        if (crashingStatements.contains(handle.statementIri())) {
            throw new IllegalStateException("scripted: unforeseen error reading " + handle.statementIri());
        }
        Deque<Failure> q = failures.get(Op.STATUS);
        Failure f = q == null ? null : q.poll();
        if (f != null) {
            throw new DepositTargetException(f.errorClass(), 0, "scripted " + f.errorClass());
        }
        return new DepositStatus(state, null, List.copyOf(files), state == RemoteState.ARCHIVED ? identifier : null);
    }

    @Override
    public List<ExistingItem> findByDoi(String doi) {
        List<ExistingItem> out = new ArrayList<>();
        call(Op.DOI, () -> {
            ExistingItem e = archivedDois.get(org.shareok.deposit.domain.Doi.key(doi));
            if (e != null) {
                out.add(e);
            }
        });
        return out;
    }

    @Override
    public List<ExistingItem> findDepositorItemsByDoi(String doi, String onBehalfOf, java.util.Collection<URI> collections,
                                                      java.util.Set<URI> ignore, boolean exhaustive) {
        depositorDoiChecks.add(onBehalfOf + " " + collections + " " + ignore);
        depositorDoiChecksExhaustive.add(exhaustive);
        if (exhaustive && tooManyToCheck) {
            throw new DepositTargetException(ErrorClass.PERMANENT, 0, "scripted: too many items to check");
        }
        if (failDepositorDoiCheck) {
            throw new DepositTargetException(ErrorClass.RETRYABLE, 0, "scripted depositor DOI check failure");
        }
        ExistingItem e = depositorDois.getOrDefault(onBehalfOf, Map.of()).get(org.shareok.deposit.domain.Doi.key(doi));
        return e == null ? List.of() : List.of(e);
    }

    @Override
    public List<DepositHandle> findDeposits(URI collection, String sourceUri, String onBehalfOf) {
        List<DepositHandle> out = new ArrayList<>();
        call(Op.RECOVER, () -> created.stream()
                .filter(c -> c.collection().equals(collection) && sourceUri.equals(c.source()))
                .forEach(c -> out.add(c.handle())));
        return out;
    }

    @Override
    public void withdraw(DepositHandle handle, String onBehalfOf) {
        call(Op.WITHDRAW, () -> state = RemoteState.GONE);
    }
}
