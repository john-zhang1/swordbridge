package org.shareok.deposit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shareok.deposit.DepositProperties;
import org.shareok.deposit.domain.DepositState;
import org.shareok.deposit.domain.IllegalTransitionException;
import org.shareok.deposit.domain.PublicationRecord;
import org.shareok.deposit.domain.PublicationRecord.Contributor;
import org.shareok.deposit.files.FileStaging;
import org.shareok.deposit.service.DepositService.DraftInput;
import org.shareok.deposit.service.FakeDepositTarget.Op;
import org.shareok.deposit.target.DepositStatus.RemoteState;
import org.shareok.deposit.target.ErrorClass;
import org.shareok.deposit.target.TargetId;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

/** Orchestration against the real schema (deposit_service_test) with a scripted target. */
@SpringBootTest
@ActiveProfiles("it")
@TestPropertySource(properties = {"deposit.targets.location=classpath:it-targets/*.yaml",
        "deposit.vivo.namespace=https://vivo.example.edu/individual/",
        // the service-wide default; fake-target's own fallbackLogin (fallback@test.invalid) must win
        "deposit.fallback-repository-login=global-fallback@test.invalid"})
class DepositServiceIT {

    @TestConfiguration
    static class Fake {
        @Bean
        FakeDepositTarget fakeTarget() {
            return new FakeDepositTarget();
        }

        /** VIVO stand-in: the connector's real SPARQL against the VIVO-shaped fixture. */
        @Bean
        org.shareok.deposit.vivo.JenaSparqlClient vivo() {
            return new org.shareok.deposit.vivo.JenaSparqlClient("/fixtures/vivo-sample.ttl");
        }
    }

    static final TargetId TARGET = new TargetId("fake-target");
    static final Actor JANE = new Actor("jane", "jane@test.invalid", false);
    static final Actor MALLORY = new Actor("mallory", "mallory@test.invalid", false);

    @Autowired DepositService service;
    @Autowired DepositRepository repo;
    @Autowired FakeDepositTarget fake;
    @Autowired DataSource dataSource;
    @Autowired FileStaging staging;
    @Autowired DepositProperties props;
    @Autowired org.shareok.deposit.vivo.JenaSparqlClient vivo;
    @Autowired org.shareok.deposit.target.TargetRegistry targets;
    @Autowired OperatorService ops;
    static final Actor STAFF = new Actor("librarian", "librarian@test.invalid", true);

    @BeforeEach
    void clean() {
        ItDatabaseGuard.wipe(dataSource);
        fake.reset();
        vivo.queries.clear();
        vivo.updates.clear();
        vivo.failNextUpdate = false;
    }

    static PublicationRecord record(String n, String doi) {
        return new PublicationRecord("https://vivo.example.edu/individual/" + n, "Paper " + n,
                List.of(new Contributor("Depositor", "Jane", null), new Contributor("李", "伟", null)),
                doi, "2026-03-15", "Abstract", "Journal", null, List.of("SWORD"),
                "http://purl.org/ontology/bibo/AcademicArticle", "CC BY 4.0", null);
    }

    Deposit draftWithFile(String n, String doi) throws Exception {
        Deposit d = service.create(new DraftInput(TARGET, record(n, doi), true, false), JANE);
        service.addFile(d.id(), "paper-" + n + ".pdf",
                new ByteArrayInputStream(("%PDF-1.4 " + n).getBytes(StandardCharsets.US_ASCII)), JANE);
        return d;
    }

    @Test
    void happyPathRunsTheThreeStepsInOrder() throws Exception {
        Deposit d = draftWithFile("n1", "10.1/one");
        Deposit out = service.submit(d.id(), JANE);

        assertThat(out.state()).isEqualTo(DepositState.SUBMITTED);
        // DOI checked against the repository at draft creation and again at submit
        assertThat(fake.calls).containsExactly("DOI", "DOI", "CREATE", "ADD_FILE", "COMPLETE");
        assertThat(fake.files).containsExactly("paper-n1.pdf");
        assertThat(fake.lastRequest.slug()).isEqualTo(d.id().toString());
        assertThat(fake.lastRequest.onBehalfOf()).isEqualTo("jane@test.invalid");
        assertThat(fake.lastRequest.metadata().values("creator")).containsExactly("Depositor, Jane", "李, 伟");
        assertThat(out.handle()).isNotNull();
        assertThat(Files.exists(props.stagingDir().resolve(d.id().toString()))).as("staging cleaned").isFalse();
        assertThat(repo.eventSummaries(d.id())).containsExactly(
                "create: - -> DRAFT ok", "add file: - -> - ok", "validate: DRAFT -> VALIDATED ok",
                "create entry: VALIDATED -> ENTRY_CREATED ok", "send file: - -> - ok",
                "files sent: ENTRY_CREATED -> FILES_SENT ok", "complete: FILES_SENT -> SUBMITTED ok");
    }

    @Test
    void oneActiveDepositPerPublicationAndPerDoi() throws Exception {
        Deposit d = draftWithFile("n2", "10.1/two");
        assertThatThrownBy(() -> service.create(new DraftInput(TARGET, record("n2", null), true, false), JANE))
                .isInstanceOf(DuplicateDepositException.class);
        assertThatThrownBy(() -> service.create(new DraftInput(TARGET, record("other", "doi:10.1/TWO"), true, false),
                JANE)).isInstanceOf(DuplicateDepositException.class).hasMessageContaining("DOI");
        service.withdraw(d.id(), JANE);
        assertThat(service.create(new DraftInput(TARGET, record("n2", "10.1/two"), true, false), JANE).state())
                .isEqualTo(DepositState.DRAFT);
    }

    @Test
    void retryableFailureResumesFromTheLastGoodStepWithoutASecondItem() throws Exception {
        fake.failNext(Op.ADD_FILE, ErrorClass.RETRYABLE, false);
        Deposit d = draftWithFile("n3", null);
        Instant before = Instant.now();
        Deposit failed = service.submit(d.id(), JANE);

        assertThat(failed.state()).isEqualTo(DepositState.FAILED_RETRYABLE);
        assertThat(failed.lastGoodState()).isEqualTo(DepositState.ENTRY_CREATED);
        assertThat(failed.attempts()).isEqualTo(1);
        assertThat(failed.nextAttemptAt()).isBetween(before.plusSeconds(40), before.plusSeconds(80));

        Deposit done = service.retry(d.id(), Actor.WORKER);
        assertThat(done.state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(fake.calls).containsExactly("CREATE", "ADD_FILE", "STATUS", "ADD_FILE", "COMPLETE");
        assertThat(fake.files).containsExactly("paper-n3.pdf");
    }

    @Test
    void ambiguousUploadThatLandedIsReconciledNotResent() throws Exception {
        fake.failNext(Op.ADD_FILE, ErrorClass.AMBIGUOUS, true);
        Deposit d = draftWithFile("n4", null);
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(fake.files).containsExactly("paper-n4.pdf");
        assertThat(fake.calls).containsExactly("CREATE", "ADD_FILE", "STATUS", "COMPLETE");
    }

    @Test
    void ambiguousUploadThatDidNotLandIsResentOnceThenPermanent() throws Exception {
        fake.failNext(Op.ADD_FILE, ErrorClass.AMBIGUOUS, false);
        fake.failNext(Op.ADD_FILE, ErrorClass.AMBIGUOUS, false);
        Deposit d = draftWithFile("n5", null);
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.FAILED_RETRYABLE);
        Deposit second = service.retry(d.id(), Actor.WORKER);
        assertThat(second.state()).isEqualTo(DepositState.FAILED_PERMANENT);
        assertThat(second.lastErrorClass()).isEqualTo("PERMANENT");
        assertThat(fake.files).isEmpty();
    }

    // ---------------------------------------------------------------- repository duplicate check

    static org.shareok.deposit.target.DoiLookup.ExistingItem existing(String handle) {
        return new org.shareok.deposit.target.DoiLookup.ExistingItem(handle, "Already here",
                "https://hdl.handle.net/" + handle, RemoteState.ARCHIVED);
    }

    @Test
    void doiAlreadyInTheRepositoryIsRefusedAtCreateAndAtSubmit() throws Exception {
        fake.archivedDois.put("10.1/dup", existing("11244/1"));
        assertThatThrownBy(() -> service.create(new DraftInput(TARGET, record("d1", "https://doi.org/10.1/DUP"), true,
                false), JANE)).isInstanceOf(DuplicateDepositException.class)
                .hasMessageContaining("https://hdl.handle.net/11244/1")
                .satisfies(e -> assertThat(((DuplicateDepositException) e).existing())
                        .extracting(org.shareok.deposit.target.DoiLookup.ExistingItem::identifier)
                        .containsExactly("11244/1"));

        Deposit d = draftWithFile("d2", "10.1/later");
        fake.archivedDois.put("10.1/later", existing("11244/2")); // archived by someone else meanwhile
        assertThatThrownBy(() -> service.submit(d.id(), JANE)).isInstanceOf(DuplicateDepositException.class);
        assertThat(fake.calls).doesNotContain("CREATE");
    }

    static org.shareok.deposit.target.DoiLookup.ExistingItem mine(String title, RemoteState state) {
        return new org.shareok.deposit.target.DoiLookup.ExistingItem("http://fake.invalid/edit/x", title, null, state);
    }

    @Test
    void theDepositorsOwnItemInReviewIsRefusedAtCreateAndAtSubmit() throws Exception {
        fake.depositorDois.put("jane@test.invalid", java.util.Map.of("10.1/mine", mine("My earlier upload",
                RemoteState.IN_REVIEW)));
        assertThatThrownBy(() -> service.create(new DraftInput(TARGET, record("o1", "doi:10.1/MINE"), true, false), JANE))
                .isInstanceOf(DuplicateDepositException.class)
                .hasMessageContaining("already has an item with this DOI").hasMessageContaining("for review");
        assertThat(fake.depositorDoiChecks).containsExactly("jane@test.invalid [http://fake.invalid/col/1] []");

        Deposit d = draftWithFile("o2", "10.1/started-elsewhere");
        fake.depositorDois.put("jane@test.invalid", java.util.Map.of("10.1/started-elsewhere",
                mine("Started in the repository", RemoteState.IN_PROGRESS)));
        assertThatThrownBy(() -> service.submit(d.id(), JANE)).isInstanceOf(DuplicateDepositException.class)
                .satisfies(e -> assertThat(((DuplicateDepositException) e).existing())
                        .extracting(org.shareok.deposit.target.DoiLookup.ExistingItem::state)
                        .containsExactly(RemoteState.IN_PROGRESS));
        assertThat(fake.calls).doesNotContain("CREATE");
    }

    @Test
    void theFallbackAccountsItemsAreNotSearched() throws Exception {
        fake.unknownDepositors.add("jane@test.invalid");
        Actor jane = new Actor("jane", "jane@test.invalid", false, "Jane Depositor", null);
        Deposit d = service.create(new DraftInput(TARGET, record("o3", "10.1/via-fallback"), true, false), jane);
        assertThat(d.viaFallback()).isTrue();
        service.addFile(d.id(), "p.pdf", new ByteArrayInputStream("%PDF-1.4 o".getBytes(StandardCharsets.US_ASCII)), jane);
        assertThat(service.submit(d.id(), jane).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(fake.depositorDoiChecks).as("its deposits all come through this service").isEmpty();
    }

    @Test
    void aDepositorCheckThatCannotRunAllowsDraftsButBlocksSubmit() throws Exception {
        fake.failDepositorDoiCheck = true;
        Deposit d = draftWithFile("o4", "10.1/four");
        assertThatThrownBy(() -> service.submit(d.id(), JANE)).isInstanceOf(TargetUnavailableException.class);
        assertThat(fake.calls).doesNotContain("CREATE");
        fake.failDepositorDoiCheck = false;
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.SUBMITTED);
    }

    @Test
    void doiLookupOutageAllowsDraftsButBlocksSubmit() throws Exception {
        fake.failNext(Op.DOI, ErrorClass.RETRYABLE, false);
        Deposit d = draftWithFile("d3", "10.1/three"); // lenient: draft created
        fake.failNext(Op.DOI, ErrorClass.RETRYABLE, false);
        assertThatThrownBy(() -> service.submit(d.id(), JANE)).isInstanceOf(TargetUnavailableException.class);
        assertThat(fake.calls).doesNotContain("CREATE");
        assertThat(service.submit(d.id(), JANE).state()).as("works once DSpace answers").isEqualTo(DepositState.SUBMITTED);
    }

    // ---------------------------------------------------------------- entry reconciliation

    @Test
    void ambiguousCreateThatLandedIsAdoptedNotCreatedTwice() throws Exception {
        fake.failNext(Op.CREATE, ErrorClass.AMBIGUOUS, true);
        Deposit d = draftWithFile("r1", null);
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(fake.created).hasSize(1);
        assertThat(fake.calls).containsExactly("CREATE", "RECOVER", "ADD_FILE", "COMPLETE");
        assertThat(repo.eventSummaries(d.id())).contains("reconcile entry: VALIDATED -> ENTRY_CREATED ok");
    }

    @Test
    void timeoutOnCreateThatLandedIsAdopted() throws Exception {
        fake.failNext(Op.CREATE, ErrorClass.RETRYABLE, true);
        Deposit d = draftWithFile("r2", null);
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(fake.created).hasSize(1);
    }

    @Test
    void createThatDidNotLandIsRetriedSafely() throws Exception {
        fake.failNext(Op.CREATE, ErrorClass.AMBIGUOUS, false);
        Deposit d = draftWithFile("r3", null);
        Deposit failed = service.submit(d.id(), JANE);
        assertThat(failed.state()).isEqualTo(DepositState.FAILED_RETRYABLE);
        assertThat(failed.lastError()).contains("safe to retry");
        assertThat(service.retry(d.id(), Actor.WORKER).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(fake.created).hasSize(1);
        assertThat(fake.calls).containsExactly("CREATE", "RECOVER", "RECOVER", "CREATE", "ADD_FILE", "COMPLETE");
    }

    @Test
    void anItemThatAppearsAfterTheFailureIsAdoptedOnRetry() throws Exception {
        fake.failNext(Op.CREATE, ErrorClass.RETRYABLE, false);
        Deposit d = draftWithFile("r4", null);
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.FAILED_RETRYABLE);
        // The timed-out request was still being processed and finished later.
        var late = new org.shareok.deposit.target.DepositHandle(java.net.URI.create("http://fake.invalid/edit/late"),
                java.net.URI.create("http://fake.invalid/em/late"), java.net.URI.create("http://fake.invalid/st/late.rdf"));
        fake.created.add(new FakeDepositTarget.Created(late, d.collectionIri(), d.sourceUri()));
        Deposit done = service.retry(d.id(), Actor.WORKER);
        assertThat(done.state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(done.handle()).isEqualTo(late);
        assertThat(fake.calls.stream().filter("CREATE"::equals)).hasSize(1);
    }

    @Test
    void severalMatchingItemsGoToStaff() throws Exception {
        fake.failNext(Op.CREATE, ErrorClass.AMBIGUOUS, true);
        Deposit d = draftWithFile("r5", null);
        var extra = new org.shareok.deposit.target.DepositHandle(java.net.URI.create("http://fake.invalid/edit/x"),
                java.net.URI.create("http://fake.invalid/em/x"), java.net.URI.create("http://fake.invalid/st/x.rdf"));
        fake.created.add(new FakeDepositTarget.Created(extra, d.collectionIri(), d.sourceUri()));
        Deposit out = service.submit(d.id(), JANE);
        assertThat(out.state()).isEqualTo(DepositState.FAILED_PERMANENT);
        assertThat(out.lastError()).contains("2 repository items match").contains("staff must keep one");
    }

    @Test
    void recoveryThatCannotRunGoesToStaff() throws Exception {
        fake.failNext(Op.CREATE, ErrorClass.AMBIGUOUS, false);
        fake.failNext(Op.RECOVER, ErrorClass.AMBIGUOUS, false);
        Deposit d = draftWithFile("r6", null);
        Deposit out = service.submit(d.id(), JANE);
        assertThat(out.state()).isEqualTo(DepositState.FAILED_PERMANENT);
        assertThat(out.lastError()).contains("dc.identifier.slug " + d.id());
        assertThatThrownBy(() -> service.retry(d.id(), JANE)).isInstanceOf(NotAllowedException.class);
    }

    @Test
    void itemsOwnedByAnotherDepositAreNeverAdopted() throws Exception {
        Deposit first = draftWithFile("r7", null);
        fake.failNext(Op.ADD_FILE, ErrorClass.RETRYABLE, false);
        service.submit(first.id(), JANE);          // entry created and recorded, then file failed
        service.withdraw(first.id(), JANE);        // frees the publication; fake still lists the item
        Deposit second = draftWithFile("r7", null);
        fake.failNext(Op.CREATE, ErrorClass.AMBIGUOUS, false);
        Deposit out = service.submit(second.id(), JANE);
        assertThat(out.state()).as("first deposit's item is known, so not adopted").isEqualTo(DepositState.FAILED_RETRYABLE);
        assertThat(out.handle()).isNull();
    }

    @Test
    void configurationErrorPausesTheTarget() throws Exception {
        fake.failNext(Op.CREATE, ErrorClass.CONFIGURATION, false);
        Deposit a = draftWithFile("n7", null);
        assertThat(service.submit(a.id(), JANE).state()).isEqualTo(DepositState.FAILED_RETRYABLE);
        assertThat(repo.pauseReason(TARGET)).isPresent();

        Deposit b = draftWithFile("n8", null);
        assertThatThrownBy(() -> service.submit(b.id(), JANE)).isInstanceOf(TargetPausedException.class);
        assertThat(repo.get(b.id()).state()).isEqualTo(DepositState.VALIDATED);
        new JdbcTemplate(dataSource).update("UPDATE deposit SET next_attempt_at = now() - interval '1 minute'");
        assertThat(repo.claimDue(Instant.now(), Duration.ofMinutes(10), 10)).as("paused targets are skipped").isEmpty();

        repo.resumeTarget(TARGET, "it");
        assertThat(repo.claimDue(Instant.now(), Duration.ofMinutes(10), 10)).containsExactly(a.id());
        assertThat(repo.claimDue(Instant.now(), Duration.ofMinutes(10), 10)).as("leased").isEmpty();
        assertThat(service.retry(a.id(), Actor.WORKER).state()).isEqualTo(DepositState.SUBMITTED);
    }

    @Test
    void authorizationFailureIsPermanent() throws Exception {
        fake.failNext(Op.CREATE, ErrorClass.AUTHORIZATION, false);
        Deposit d = draftWithFile("n9", null);
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.FAILED_PERMANENT);
        assertThat(repo.pauseReason(TARGET)).isEmpty();
    }

    @Test
    void retriesStopAfterMaxAttempts() throws Exception {
        for (int i = 0; i < props.maxAttempts(); i++) {
            fake.failNext(Op.COMPLETE, ErrorClass.RETRYABLE, false);
        }
        Deposit d = draftWithFile("n10", null);
        Deposit cur = service.submit(d.id(), JANE);
        int tries = 1;
        while (cur.state() == DepositState.FAILED_RETRYABLE) {
            cur = service.retry(d.id(), Actor.WORKER);
            tries++;
        }
        assertThat(cur.state()).isEqualTo(DepositState.FAILED_PERMANENT);
        assertThat(tries).isEqualTo(props.maxAttempts());
        assertThat(fake.calls.stream().filter("CREATE"::equals)).hasSize(1);
    }

    @Test
    void refreshDetectsArchiveAndRejection() throws Exception {
        Deposit a = draftWithFile("n11", null);
        service.submit(a.id(), JANE);
        assertThat(service.refresh(a.id(), JANE).state()).isEqualTo(DepositState.SUBMITTED);
        fake.state = RemoteState.ARCHIVED;
        fake.identifier = "11244/999";
        Deposit archived = service.refresh(a.id(), Actor.WORKER);
        assertThat(archived.state()).isEqualTo(DepositState.ARCHIVED);
        assertThat(archived.remoteIdentifier()).isEqualTo("11244/999");

        fake.reset();
        Deposit b = draftWithFile("n12", null);
        service.submit(b.id(), JANE);
        fake.state = RemoteState.IN_PROGRESS; // a reviewer sent it back to the workspace
        assertThat(service.refresh(b.id(), Actor.WORKER).state()).as("one sighting").isEqualTo(DepositState.SUBMITTED);
        aPollIntervalLater(b);
        assertThat(service.refresh(b.id(), Actor.WORKER).state()).isEqualTo(DepositState.REJECTED);
    }

    // ---- a rejection is confirmed, never taken from one answer; staff can undo a wrong one

    /** Makes the first sighting of a rejection look deposit.rejection-confirm-after old. */
    private void aPollIntervalLater(Deposit d) {
        assertThat(new JdbcTemplate(dataSource).update(
                "UPDATE deposit SET rejection_seen_at = rejection_seen_at - interval '1 hour' WHERE id = ? "
                        + "AND rejection_seen_at IS NOT NULL", d.id())).as("a sighting is recorded").isEqualTo(1);
    }

    private Deposit submitted(String n) throws Exception {
        Deposit d = draftWithFile(n, null);
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.SUBMITTED);
        return d;
    }

    @Test
    void oneAnswerThatTheItemIsGoneRejectsNothing() throws Exception {
        Deposit d = submitted("j1");
        fake.state = RemoteState.GONE;
        // however often it is asked within the confirmation time (a depositor pressing refresh)
        for (int i = 0; i < 3; i++) {
            assertThat(service.refresh(d.id(), JANE).state()).isEqualTo(DepositState.SUBMITTED);
        }
        assertThat(repo.eventSummaries(d.id()).stream().filter(e -> e.startsWith("rejection seen"))).hasSize(1);

        fake.state = RemoteState.IN_REVIEW; // it was a blip
        assertThat(service.refresh(d.id(), Actor.WORKER).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(repo.eventSummaries(d.id())).contains("rejection seen: - -> - not confirmed");

        // a later sighting starts again from nothing: the old one does not count towards it
        fake.state = RemoteState.GONE;
        assertThat(service.refresh(d.id(), Actor.WORKER).state()).isEqualTo(DepositState.SUBMITTED);
        aPollIntervalLater(d);
        assertThat(service.refresh(d.id(), Actor.WORKER).state()).isEqualTo(DepositState.REJECTED);
        assertThat(repo.events(d.id()).getLast().detail()).isEqualTo("deleted from the repository");
    }

    @Test
    void aDifferentKindOfSightingStartsTheClockAgain() throws Exception {
        Deposit d = submitted("j2");
        fake.state = RemoteState.GONE;
        service.refresh(d.id(), Actor.WORKER);
        aPollIntervalLater(d);
        fake.state = RemoteState.IN_PROGRESS; // not the same thing seen twice
        assertThat(service.refresh(d.id(), Actor.WORKER).state()).isEqualTo(DepositState.SUBMITTED);
    }

    @Test
    void aFailedPollNeitherConfirmsNorVoidsASighting() throws Exception {
        Deposit d = submitted("j3");
        fake.state = RemoteState.IN_PROGRESS;
        service.refresh(d.id(), Actor.WORKER);
        aPollIntervalLater(d);
        fake.failNext(Op.STATUS, ErrorClass.RETRYABLE, false);
        assertThat(service.refresh(d.id(), Actor.WORKER).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(service.refresh(d.id(), Actor.WORKER).state()).isEqualTo(DepositState.REJECTED);
    }

    // ---- the duplicate check before sending is complete or it blocks; it never passes half-done

    @Test
    void draftsAreCheckedQuicklyButSubmitChecksEveryItemOfTheDepositor() throws Exception {
        Deposit d = draftWithFile("q1", "10.5/q1");
        assertThat(fake.depositorDoiChecksExhaustive).containsExactly(false);
        service.submit(d.id(), JANE);
        assertThat(fake.depositorDoiChecksExhaustive).containsExactly(false, true);
    }

    @Test
    void aDuplicateCheckThatCannotBeCompletedBlocksSubmitAndSendsNothing() throws Exception {
        fake.tooManyToCheck = true;
        Deposit d = draftWithFile("q2", "10.5/q2"); // the draft is still made: its check may be partial
        assertThatThrownBy(() -> service.submit(d.id(), JANE)).isInstanceOf(TargetUnavailableException.class)
                .hasMessageContaining("too many");
        assertThat(fake.calls).doesNotContain("CREATE");
        assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.VALIDATED);
    }

    // ---- the worker resumes sending that stopped part-way

    private List<UUID> stuckNow() {
        return repo.stuckUnclaimed(Instant.now().minus(props.worker().lease()), 20);
    }

    private void untouchedForAnHour(Deposit d) {
        new JdbcTemplate(dataSource).update("UPDATE deposit SET updated_at = now() - interval '1 hour' WHERE id = ?",
                d.id());
    }

    @Test
    void aSendThatDiedAfterTheEntryWasAttemptedIsResumedWithoutASecondItem() throws Exception {
        Deposit d = draftWithFile("s1", null);
        fake.crashAfterCreate = new ConcurrentChangeException("the service stopped here");
        assertThatThrownBy(() -> service.submit(d.id(), JANE)).isInstanceOf(ConcurrentChangeException.class);
        assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.VALIDATED);
        assertThat(stuckNow()).as("not while it may still be in hand").doesNotContain(d.id());

        untouchedForAnHour(d);
        assertThat(stuckNow()).contains(d.id());
        assertThat(service.failStuck(d.id())).isTrue();
        Deposit queued = repo.get(d.id());
        assertThat(queued.state()).isEqualTo(DepositState.FAILED_RETRYABLE);
        assertThat(queued.attempts()).isEqualTo(1);
        assertThat(queued.nextAttemptAt()).isNotNull();
        assertThat(stuckNow()).doesNotContain(d.id());

        assertThat(service.retry(d.id(), Actor.WORKER).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(fake.created).hasSize(1);
    }

    @Test
    void aRetryThatDiedMidSendIsResumedAndSendsEachFileOnce() throws Exception {
        fake.failNext(Op.ADD_FILE, ErrorClass.RETRYABLE, false);
        Deposit d = draftWithFile("s2", null);
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.FAILED_RETRYABLE);
        // what retry() does first; then the worker dies before sending anything
        repo.transition(d.id(), DepositState.FAILED_RETRYABLE, DepositState.ENTRY_CREATED, Actor.WORKER.id(), "retry",
                null);
        untouchedForAnHour(d);

        assertThat(stuckNow()).contains(d.id());
        assertThat(service.failStuck(d.id())).isTrue();
        assertThat(repo.get(d.id()).lastGoodState()).isEqualTo(DepositState.ENTRY_CREATED);
        assertThat(service.retry(d.id(), Actor.WORKER).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(fake.files).containsExactly("paper-s2.pdf");
        assertThat(fake.created).hasSize(1);
    }

    @Test
    void aDepositSomeoneIsSendingIsNeverTreatedAsStuck() throws Exception {
        fake.failNext(Op.ADD_FILE, ErrorClass.RETRYABLE, false);
        Deposit d = draftWithFile("s3", null);
        service.submit(d.id(), JANE);
        repo.transition(d.id(), DepositState.FAILED_RETRYABLE, DepositState.ENTRY_CREATED, Actor.WORKER.id(), "retry",
                null);
        untouchedForAnHour(d);
        UUID sender = repo.claimSending(d.id(), Duration.ofMinutes(10)).orElseThrow();
        assertThat(stuckNow()).doesNotContain(d.id());
        assertThat(service.failStuck(d.id())).isFalse();
        assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.ENTRY_CREATED);
        repo.releaseSending(d.id(), sender);
    }

    @Test
    void aValidatedDepositThatWasNeverSentIsLeftToItsDepositor() throws Exception {
        Deposit d = validatedButNotSent("s4"); // submit was refused before anything went out
        untouchedForAnHour(d);
        assertThat(stuckNow()).doesNotContain(d.id());
    }

    @Test
    void aDepositThatKeepsGettingStuckGoesToStaffAfterMaxAttempts() throws Exception {
        fake.failNext(Op.ADD_FILE, ErrorClass.RETRYABLE, false);
        Deposit d = draftWithFile("s5", null);
        service.submit(d.id(), JANE); // attempt 1
        for (int i = 2; i <= props.maxAttempts(); i++) {
            repo.transition(d.id(), repo.get(d.id()).state(), DepositState.ENTRY_CREATED, Actor.WORKER.id(), "retry", null);
            assertThat(service.failStuck(d.id())).isTrue();
        }
        assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.FAILED_PERMANENT);
    }

    // ---- abandoned drafts are withdrawn

    private void idleFor(Deposit d, int days) {
        JdbcTemplate db = new JdbcTemplate(dataSource);
        db.update("UPDATE deposit SET updated_at = now() - make_interval(days => ?) WHERE id = ?", days, d.id());
        db.update("UPDATE deposit_file SET created_at = now() - make_interval(days => ?) WHERE deposit_id = ?", days,
                d.id());
    }

    @Test
    void anAbandonedDraftIsWithdrawnAndItsPublicationReleased() throws Exception {
        Deposit d = draftWithFile("x1", "10.7/x1");
        idleFor(d, 89);
        assertThat(service.expireIdleDrafts(20)).as("not yet").isZero();
        assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.DRAFT);

        idleFor(d, 91);
        assertThat(service.expireIdleDrafts(20)).isEqualTo(1);
        assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.WITHDRAWN);
        assertThat(repo.eventSummaries(d.id())).contains("expire draft: DRAFT -> WITHDRAWN ok");
        assertThat(Files.exists(props.stagingDir().resolve(d.id().toString()))).as("its files are deleted").isFalse();
        assertThat(fake.calls).as("nothing to delete in the repository").doesNotContain("WITHDRAW");
        // a co-author can now deposit it
        assertThat(service.create(new DraftInput(TARGET, record("x1", "10.7/x1"), true, false), MALLORY).state())
                .isEqualTo(DepositState.DRAFT);
    }

    @Test
    void workingOnADraftKeepsIt() throws Exception {
        Deposit edited = draftWithFile("x3", null);
        idleFor(edited, 95);
        service.updateDraft(edited.id(), new DraftInput(TARGET, record("x3", null), true, false), JANE);

        Deposit uploaded = draftWithFile("x4", null);
        idleFor(uploaded, 95);
        new JdbcTemplate(dataSource).update("UPDATE deposit_file SET created_at = now() WHERE deposit_id = ?",
                uploaded.id());

        assertThat(service.expireIdleDrafts(20)).isZero();
        assertThat(repo.get(edited.id()).state()).isEqualTo(DepositState.DRAFT);
        assertThat(repo.get(uploaded.id()).state()).isEqualTo(DepositState.DRAFT);
    }

    @Test
    void onlyDraftsExpire() throws Exception {
        Deposit inReview = submitted("x5");
        fake.failNext(Op.CREATE, ErrorClass.PERMANENT, false);
        Deposit failed = draftWithFile("x6", null);
        service.submit(failed.id(), JANE);
        for (Deposit d : List.of(inReview, failed)) {
            idleFor(d, 400);
        }
        assertThat(service.expireIdleDrafts(20)).isZero();
        assertThat(repo.get(inReview.id()).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(repo.get(failed.id()).state()).isEqualTo(DepositState.FAILED_PERMANENT);
    }

    // ---- one deposit cannot fill the staging disk

    private static ByteArrayInputStream pdfOf(int bytes) {
        byte[] b = new byte[bytes];
        java.util.Arrays.fill(b, (byte) 'x');
        System.arraycopy("%PDF-1.4 ".getBytes(StandardCharsets.US_ASCII), 0, b, 0, 9);
        return new ByteArrayInputStream(b);
    }

    @Test
    void aDepositHoldsAtMostTheConfiguredNumberOfFiles() throws Exception {
        int max = service.uploadLimits().maxFiles();
        Deposit d = service.create(new DraftInput(TARGET, record("u1", null), true, false), JANE);
        for (int i = 1; i <= max; i++) {
            service.addFile(d.id(), "f" + i + ".pdf", pdfOf(100), JANE);
        }
        assertThatThrownBy(() -> service.addFile(d.id(), "one-too-many.pdf", pdfOf(100), JANE))
                .isInstanceOf(org.shareok.deposit.files.RejectedFileException.class).hasMessageContaining(max + " files");
        assertThat(repo.files(d.id())).hasSize(max);

        service.removeFile(d.id(), repo.files(d.id()).get(0).id(), JANE); // removing one makes room
        service.addFile(d.id(), "replacement.pdf", pdfOf(100), JANE);
    }

    @Test
    void aDepositHoldsAtMostTheConfiguredTotalSize() throws Exception {
        assertThat(service.uploadLimits().maxTotalBytes()).isEqualTo(1500 * 1024L);
        Deposit d = service.create(new DraftInput(TARGET, record("u2", null), true, false), JANE);
        service.addFile(d.id(), "a.pdf", pdfOf(900 * 1024), JANE);
        assertThatThrownBy(() -> service.addFile(d.id(), "b.pdf", pdfOf(700 * 1024), JANE))
                .isInstanceOf(org.shareok.deposit.files.RejectedFileException.class).hasMessageContaining("in total");
        assertThat(repo.files(d.id())).extracting(DepositFile::filename).containsExactly("a.pdf");
        assertThat(staging.entries(d.id())).as("nothing of the refused file is left on disk").hasSize(1);

        service.addFile(d.id(), "c.pdf", pdfOf(500 * 1024), JANE); // what still fits is accepted
    }

    @Test
    void theRepositorysPerFileLimitStillHasItsOwnMessage() throws Exception {
        Deposit d = service.create(new DraftInput(TARGET, record("u3", null), true, false), JANE);
        assertThatThrownBy(() -> service.addFile(d.id(), "big.pdf", pdfOf(1024 * 1024 + 1), JANE))
                .isInstanceOf(org.shareok.deposit.files.RejectedFileException.class)
                .hasMessageContaining("larger than the repository accepts (1 MB)");
    }

    // ---- one deposit that cannot be polled must not hold up the others

    @Test
    void aDepositWhosePollKeepsFailingGoesToTheBackOfTheQueue() throws Exception {
        Deposit broken = submitted("w1");
        Deposit fine = submitted("w2");
        fake.crashingStatements.add(repo.get(broken.id()).handle().statementIri());
        JdbcTemplate db = new JdbcTemplate(dataSource);
        db.update("UPDATE deposit SET updated_at = now() - interval '2 hours' WHERE id = ?", broken.id()); // first in line
        db.update("UPDATE deposit SET updated_at = now() - interval '1 hour' WHERE id = ?", fine.id());
        Instant due = Instant.now().minus(props.statusPollInterval());
        assertThat(repo.submittedBefore(due, 20)).containsExactly(broken.id(), fine.id());
        fake.state = RemoteState.ARCHIVED;
        fake.identifier = "11244/777";

        new DepositWorker(repo, service, props, java.time.Clock.systemUTC()).tick();

        assertThat(repo.get(fine.id()).state()).as("the one behind it was still polled")
                .isIn(DepositState.ARCHIVED, DepositState.LINKED);
        assertThat(repo.get(broken.id()).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(repo.submittedBefore(due, 20)).as("and it waits its turn again, not at the head of every tick")
                .doesNotContain(broken.id());
    }

    private Deposit rejected(String n) throws Exception {
        Deposit d = submitted(n);
        fake.state = RemoteState.GONE;
        service.refresh(d.id(), Actor.WORKER);
        aPollIntervalLater(d);
        assertThat(service.refresh(d.id(), Actor.WORKER).state()).isEqualTo(DepositState.REJECTED);
        return d;
    }

    @Test
    void staffPutAWronglyRejectedDepositBackInReview() throws Exception {
        Deposit d = rejected("j4");
        assertThatThrownBy(() -> ops.reopenRejected(d.id(), JANE)).isInstanceOf(NotStaffException.class);

        // the repository still says gone: it stays returned
        assertThatThrownBy(() -> ops.reopenRejected(d.id(), STAFF)).isInstanceOf(IllegalTransitionException.class);
        assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.REJECTED);

        fake.state = RemoteState.IN_REVIEW;
        assertThat(ops.reopenRejected(d.id(), STAFF).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(repo.eventSummaries(d.id())).contains("put back in review: REJECTED -> SUBMITTED ok");
        // and it holds its publication again
        assertThatThrownBy(() -> service.create(new DraftInput(TARGET, record("j4", null), true, false), JANE))
                .isInstanceOf(DuplicateDepositException.class);
    }

    @Test
    void aWronglyRejectedDepositThatIsPublishedBecomesArchivedAtOnce() throws Exception {
        Deposit d = rejected("j5");
        fake.state = RemoteState.ARCHIVED;
        fake.identifier = "11244/555";
        Deposit out = ops.reopenRejected(d.id(), STAFF);
        assertThat(out.state()).isIn(DepositState.ARCHIVED, DepositState.LINKED);
        assertThat(out.remoteIdentifier()).isEqualTo("11244/555");
    }

    @Test
    void aRejectedDepositWhoseWorkWasDepositedAgainCannotBePutBack() throws Exception {
        Deposit d = rejected("j6");
        fake.state = RemoteState.IN_REVIEW;
        service.create(new DraftInput(TARGET, record("j6", null), true, false), JANE); // the slot is taken
        assertThatThrownBy(() -> ops.reopenRejected(d.id(), STAFF)).isInstanceOf(DuplicateDepositException.class);
        assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.REJECTED);
    }

    @Test
    void withdrawDeletesTheRemoteItemOnlyBeforeSubmission() throws Exception {
        fake.failNext(Op.ADD_FILE, ErrorClass.RETRYABLE, false);
        Deposit d = draftWithFile("n13", null);
        service.submit(d.id(), JANE); // entry exists, file failed
        assertThat(service.withdraw(d.id(), JANE).state()).isEqualTo(DepositState.WITHDRAWN);
        assertThat(fake.calls).endsWith("WITHDRAW");

        Deposit s = draftWithFile("n14", null);
        service.submit(s.id(), JANE);
        assertThatThrownBy(() -> service.withdraw(s.id(), JANE)).isInstanceOf(IllegalTransitionException.class);
    }

    @Test
    void depositsAreInvisibleToOtherUsers() throws Exception {
        Deposit d = draftWithFile("n15", null);
        assertThatThrownBy(() -> service.get(d.id(), MALLORY)).isInstanceOf(NotAllowedException.class);
        assertThatThrownBy(() -> service.submit(d.id(), MALLORY)).isInstanceOf(NotAllowedException.class);
        assertThatThrownBy(() -> service.withdraw(d.id(), MALLORY)).isInstanceOf(NotAllowedException.class);
        assertThatThrownBy(() -> service.get(UUID.randomUUID(), JANE)).isInstanceOf(NotAllowedException.class);
    }

    @Test
    void validationBlocksIncompleteDrafts() {
        Deposit d = service.create(new DraftInput(TARGET, record("n16", null), false, false), JANE);
        assertThatThrownBy(() -> service.submit(d.id(), JANE)).isInstanceOf(ValidationFailedException.class)
                .satisfies(e -> assertThat(((ValidationFailedException) e).problems())
                        .extracting(DepositValidator.Problem::field).containsExactlyInAnyOrder("rightsAttested", "files"));
        assertThat(fake.calls).isEmpty();
    }

    @Test
    void draftFromVivoIsPrefilledAndSubmits() throws Exception {
        String uri = "https://vivo.example.edu/individual/n100";
        Deposit d = service.createFromVivo(TARGET, uri, true, false, JANE);
        assertThat(d.record().title()).isEqualTo("Quantum dots in soil");
        assertThat(d.record().contributors()).extracting(Contributor::displayName)
                .containsExactly("Depositor, Jane Q.", "李, 伟", "Øvergård, Åse", "SHAREOK Consortium", "Smith, John");
        assertThat(d.doi()).isEqualTo("https://doi.org/10.1234/QD.2026.7");
        assertThat(vivo.queries).hasSize(4); // core, authors, author emails, subjects

        service.addFile(d.id(), "qd.pdf", new ByteArrayInputStream("%PDF-1.4 qd".getBytes(StandardCharsets.US_ASCII)),
                JANE);
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(fake.lastRequest.metadata().first("source")).isEqualTo(uri);
        assertThat(fake.lastRequest.metadata().first("type")).isEqualTo("Article");
    }

    @Test
    void duplicateVivoDraftIsRefusedBeforeQueryingVivo() {
        service.createFromVivo(TARGET, "https://vivo.example.edu/individual/n101", true, true, JANE);
        vivo.queries.clear();
        assertThatThrownBy(() -> service.createFromVivo(TARGET, "https://vivo.example.edu/individual/n101", true,
                true, JANE)).isInstanceOf(DuplicateDepositException.class);
        assertThat(vivo.queries).isEmpty();
    }

    @Test
    void invalidVivoUrisNeverReachVivo() {
        assertThatThrownBy(() -> service.createFromVivo(TARGET, "https://evil.example.org/x", true, true, JANE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.createFromVivo(TARGET, "https://vivo.example.edu/individual/p1", true, true,
                JANE)).isInstanceOf(org.shareok.deposit.vivo.PublicationNotFoundException.class);
        assertThat(repo.listByDepositor(JANE.id())).isEmpty();
    }

    // ---------------------------------------------------------------- VIVO write-back

    private static final String KB2_LINK_QUERY = """
            PREFIX vcard: <http://www.w3.org/2006/vcard/ns#>
            PREFIX obo: <http://purl.obolibrary.org/obo/>
            SELECT ?url WHERE { <https://vivo.example.edu/individual/%s> obo:ARG_2000028 ?v .
                                ?v vcard:hasURL ?l . ?l vcard:url ?url }""";

    private Deposit archivedFromVivo(String local) throws Exception {
        Deposit d = service.createFromVivo(TARGET, "https://vivo.example.edu/individual/" + local, true, false, JANE);
        service.addFile(d.id(), "x.pdf", new ByteArrayInputStream("%PDF-1.4 x".getBytes(StandardCharsets.US_ASCII)), JANE);
        PublicationRecord r = repo.get(d.id()).record();
        var authors = r.contributors().isEmpty() ? List.of(new Contributor("Depositor", "Jane", null)) : r.contributors();
        service.updateDraft(d.id(), new DraftInput(TARGET, new PublicationRecord(r.sourceUri(), r.title(), authors,
                r.doi(), r.issued() == null ? "2026" : r.issued(), r.abstractText(), r.venue(), r.issn(), r.subjects(),
                r.type(), "CC BY 4.0", null), true, false), JANE);
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.SUBMITTED);
        fake.state = RemoteState.ARCHIVED;
        fake.identifier = "11244/" + local.hashCode();
        return d;
    }

    @Test
    void archivedDepositsAreLinkedFromTheirVivoPublication() throws Exception {
        Deposit d = archivedFromVivo("n100");
        Deposit linked = service.refresh(d.id(), Actor.WORKER);
        assertThat(linked.state()).isEqualTo(DepositState.LINKED);
        String url = "https://hdl.handle.net/" + fake.identifier;
        assertThat(vivo.select(KB2_LINK_QUERY.formatted("n100"))).extracting(row -> row.get("url").value())
                .containsExactly(url);
        assertThat(repo.eventSummaries(d.id())).contains("link in VIVO: ARCHIVED -> LINKED ok");
    }

    @Test
    void vivoOutageLeavesItArchivedAndTheWorkerLinksItLater() throws Exception {
        Deposit d = archivedFromVivo("n101");
        vivo.failNextUpdate = true;
        assertThat(service.refresh(d.id(), Actor.WORKER).state()).as("archived, link pending").isEqualTo(DepositState.ARCHIVED);
        new JdbcTemplate(dataSource).update("UPDATE deposit SET updated_at = now() - interval '1 hour' WHERE id = ?", d.id());
        assertThat(repo.archivedToLink(Instant.now(), 10)).containsExactly(d.id());
        assertThat(service.linkInVivo(d.id(), Actor.WORKER).state()).isEqualTo(DepositState.LINKED);
        assertThat(vivo.updates).hasSize(2);
    }

    @Test
    void depositsThatDidNotComeFromVivoAreSkippedOnce() throws Exception {
        Deposit a = draftWithFile("not-in-vivo", null); // namespace URI, but no such VIVO publication
        service.submit(a.id(), JANE);
        fake.state = RemoteState.ARCHIVED;
        fake.identifier = "11244/1";
        assertThat(service.refresh(a.id(), Actor.WORKER).state()).isEqualTo(DepositState.ARCHIVED);
        assertThat(repo.eventSummaries(a.id())).contains("link in VIVO: - -> - skipped");
        new JdbcTemplate(dataSource).update("UPDATE deposit SET updated_at = now() - interval '1 hour' WHERE id = ?", a.id());
        assertThat(repo.archivedToLink(Instant.now(), 10)).as("not retried").isEmpty();
        assertThat(vivo.updates).isEmpty();
    }

    // ---------------------------------------------------------------- depositor, collections, metadata-only

    @Test
    void researcherWithoutAnAccountDepositsThroughTheFallbackAccount() throws Exception {
        fake.unknownDepositors.add("jane@test.invalid");
        Actor jane = new Actor("jane", "jane@test.invalid", false, "Jane Depositor", "0000-0002-1825-0097");
        Deposit d = service.create(new DraftInput(TARGET, record("f1", null), true, false), jane);
        assertThat(d.depositorLogin()).isEqualTo("fallback@test.invalid");
        assertThat(d.fallbackFor()).isEqualTo("Jane Depositor (ORCID 0000-0002-1825-0097; campus id jane); no SHAREOK account");
        service.addFile(d.id(), "p.pdf", new ByteArrayInputStream("%PDF-1.4 f".getBytes(StandardCharsets.US_ASCII)), jane);
        assertThat(service.submit(d.id(), jane).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(fake.lastRequest.onBehalfOf()).isEqualTo("fallback@test.invalid");
        assertThat(fake.lastRequest.metadata().first("provenance")).contains("on behalf of Jane Depositor")
                .contains("0000-0002-1825-0097");
    }

    @Test
    void researcherWithAnAccountButNoCollectionAlsoUsesTheFallback() {
        fake.depositorCollections.put("jane@test.invalid", List.of());
        Deposit d = service.create(new DraftInput(TARGET, record("f2", null), true, false), JANE);
        assertThat(d.depositorLogin()).isEqualTo("fallback@test.invalid");
        assertThat(d.fallbackFor()).endsWith("no SHAREOK collection they may submit to");
    }

    @Test
    void researcherWithAnAccountDepositsInTheirOwnName() {
        Deposit d = service.create(new DraftInput(TARGET, record("f3", null), true, false), JANE);
        assertThat(d.depositorLogin()).isEqualTo("jane@test.invalid");
        assertThat(d.viaFallback()).isFalse();
    }

    @Test
    void collectionsFollowTheDepositorsPermissions() {
        java.net.URI one = java.net.URI.create("http://fake.invalid/col/1");
        java.net.URI two = java.net.URI.create("http://fake.invalid/col/2");
        fake.depositorCollections.put("jane@test.invalid", List.of(two, one));
        Deposit d = service.create(new DraftInput(TARGET, record("c1", null), true, false), JANE);
        assertThat(d.collectionIri()).as("the profile default, when allowed").isEqualTo(one);
        assertThat(service.chooseCollection(d.id(), two, JANE).collectionIri()).isEqualTo(two);
        assertThatThrownBy(() -> service.chooseCollection(d.id(), java.net.URI.create("http://fake.invalid/col/9"), JANE))
                .isInstanceOf(IllegalArgumentException.class);
        fake.depositorCollections.put("jane@test.invalid", List.of(two));
        assertThat(service.create(new DraftInput(TARGET, record("c2", null), true, false), JANE).collectionIri())
                .as("else the first they may use").isEqualTo(two);
    }

    @Test
    void metadataOnlyDepositsSendNoFiles() {
        Deposit d = service.create(new DraftInput(TARGET, record("m-only", null), true, true), JANE);
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(fake.calls).containsExactly("CREATE", "COMPLETE");
    }

    @Test
    void auditTrailIsAppendOnly() throws Exception {
        Deposit d = draftWithFile("n17", null);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        // as the runtime role: no privilege at all (AuditTrailIT); as a single owner role: the trigger
        String refused = "(?s).*(append-only|permission denied).*";
        assertThatThrownBy(() -> jdbc.update("UPDATE deposit_event SET outcome = 'x' WHERE deposit_id = ?", d.id()))
                .rootCause().hasMessageMatching(refused);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM deposit_event WHERE deposit_id = ?", d.id()))
                .rootCause().hasMessageMatching(refused);
    }

    // ------------------------------------------------------------------ staging retention

    /** Makes a deposit (and, optionally, its files) look untouched for {@code days}. */
    void age(UUID id, int days, boolean files) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("UPDATE deposit SET updated_at = now() - make_interval(days => ?) WHERE id = ?", days, id);
        if (files) {
            jdbc.update("UPDATE deposit_file SET created_at = now() - make_interval(days => ?) WHERE deposit_id = ?",
                    days, id);
        }
    }

    java.nio.file.Path stagedPath(UUID id) {
        return staging.path(repo.files(id).get(0).storageKey());
    }

    /** Writes a file straight into the staging area, as a crash or a failed clean-up would leave it. */
    java.nio.file.Path leftover(UUID depositId, String name, Duration old) throws Exception {
        java.nio.file.Path dir = props.stagingDir().resolve(depositId.toString());
        Files.createDirectories(dir);
        java.nio.file.Path p = dir.resolve(name);
        Files.writeString(p, "%PDF-1.4 leftover");
        Files.setLastModifiedTime(p, java.nio.file.attribute.FileTime.from(Instant.now().minus(old)));
        return p;
    }

    @Test
    void idleDraftLosesItsFilesButKeepsItsDetails() throws Exception {
        Deposit d = draftWithFile("ret1", "10.1/ret1");
        java.nio.file.Path bytes = stagedPath(d.id());
        age(d.id(), 8, true);

        DepositService.SweepResult r = service.sweepStaging(20);

        assertThat(r.idleDeposits()).isEqualTo(1);
        assertThat(r.idleFiles()).isEqualTo(1);
        assertThat(Files.exists(bytes)).isFalse();
        Deposit after = service.get(d.id(), JANE);
        assertThat(after.state()).isEqualTo(DepositState.DRAFT);
        assertThat(after.filesExpired()).isTrue();
        assertThat(after.record().title()).isEqualTo("Paper ret1");
        assertThat(service.files(d.id(), JANE)).isEmpty();
        assertThat(repo.eventSummaries(d.id())).last().isEqualTo("expire files: - -> - ok");
        assertThatThrownBy(() -> service.submit(d.id(), JANE)).isInstanceOf(ValidationFailedException.class);

        assertThat(service.sweepStaging(20).idleDeposits()).as("nothing left to expire").isZero();
        service.addFile(d.id(), "again.pdf", new ByteArrayInputStream("%PDF-1.4 x".getBytes(StandardCharsets.US_ASCII)),
                JANE);
        assertThat(service.get(d.id(), JANE).filesExpired()).as("upload clears the notice").isFalse();
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.SUBMITTED);
    }

    @Test
    void idleValidatedDraftGoesBackToDraft() throws Exception {
        Deposit d = draftWithFile("ret2", null);
        repo.transition(d.id(), DepositState.DRAFT, DepositState.VALIDATED, "jane", "validate", null);
        age(d.id(), 8, true);

        service.sweepStaging(20);

        Deposit after = repo.get(d.id());
        assertThat(after.state()).isEqualTo(DepositState.DRAFT);
        assertThat(after.filesExpired()).isTrue();
        assertThat(repo.eventSummaries(d.id())).last().isEqualTo("expire files: VALIDATED -> DRAFT ok");
    }

    @Test
    void recentActivityKeepsTheFiles() throws Exception {
        Deposit edited = draftWithFile("ret3", null);   // old upload, recent edit
        new JdbcTemplate(dataSource).update(
                "UPDATE deposit_file SET created_at = now() - interval '8 days' WHERE deposit_id = ?", edited.id());
        Deposit uploaded = draftWithFile("ret4", null); // old draft, recent upload
        age(uploaded.id(), 8, false);
        Deposit young = draftWithFile("ret5", null);
        age(young.id(), 6, true);

        assertThat(service.sweepStaging(20).idleDeposits()).isZero();
        for (Deposit d : List.of(edited, uploaded, young)) {
            assertThat(Files.exists(stagedPath(d.id()))).as(d.record().title()).isTrue();
            assertThat(repo.get(d.id()).filesExpired()).isFalse();
        }
    }

    @Test
    void depositsBeingSentOrWithStaffKeepTheirFilesWhateverTheirAge() throws Exception {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        List<Deposit> kept = new java.util.ArrayList<>();
        for (DepositState s : List.of(DepositState.ENTRY_CREATED, DepositState.FILES_SENT,
                DepositState.FAILED_RETRYABLE, DepositState.FAILED_PERMANENT)) {
            Deposit d = draftWithFile("ret-" + s, null);
            jdbc.update("UPDATE deposit SET state = ? WHERE id = ?", s.name(), d.id());
            age(d.id(), 30, true);
            Files.setLastModifiedTime(stagedPath(d.id()),
                    java.nio.file.attribute.FileTime.from(Instant.now().minus(Duration.ofDays(30))));
            kept.add(d);
        }

        assertThat(service.sweepStaging(20).idleDeposits()).isZero();
        for (Deposit d : kept) {
            assertThat(Files.exists(stagedPath(d.id()))).as(repo.get(d.id()).state().name()).isTrue();
        }
    }

    @Test
    void filesNoDepositCanSendAreDeleted() throws Exception {
        Deposit draft = draftWithFile("ret6", null);
        java.nio.file.Path referenced = stagedPath(draft.id());
        Files.setLastModifiedTime(referenced, java.nio.file.attribute.FileTime.from(Instant.now().minus(Duration.ofDays(2))));
        java.nio.file.Path unreferenced = leftover(draft.id(), UUID.randomUUID().toString(), Duration.ofHours(2));
        java.nio.file.Path partial = leftover(draft.id(), UUID.randomUUID() + ".part", Duration.ofHours(2));
        java.nio.file.Path uploading = leftover(draft.id(), UUID.randomUUID() + ".part", Duration.ofMinutes(1));

        Deposit submitted = service.create(new DraftInput(TARGET, record("ret7", null), true, true), JANE);
        service.submit(submitted.id(), JANE);
        java.nio.file.Path afterSubmit = leftover(submitted.id(), UUID.randomUUID().toString(), Duration.ofHours(2));
        UUID gone = UUID.randomUUID();
        java.nio.file.Path ofDeletedDeposit = leftover(gone, UUID.randomUUID().toString(), Duration.ofDays(1));
        java.nio.file.Path notOurs = props.stagingDir().resolve("not-a-deposit");
        Files.createDirectories(notOurs);

        int orphans = service.sweepStaging(20).orphanFiles();

        assertThat(orphans).isGreaterThanOrEqualTo(4);
        assertThat(Files.exists(referenced)).as("a draft's own file").isTrue();
        assertThat(Files.exists(uploading)).as("an upload in progress").isTrue();
        assertThat(Files.exists(unreferenced)).as("no database row").isFalse();
        assertThat(Files.exists(partial)).as("an abandoned upload").isFalse();
        assertThat(Files.exists(afterSubmit)).as("left after SUBMITTED").isFalse();
        assertThat(Files.exists(afterSubmit.getParent())).isFalse();
        assertThat(Files.exists(ofDeletedDeposit.getParent())).as("deposit no longer in the database").isFalse();
        assertThat(Files.isDirectory(notOurs)).as("not a deposit directory").isTrue();
        assertThat(service.files(draft.id(), JANE)).hasSize(1);
    }

    // ------------------------------------------------------------------ per-repository settings

    @Test
    void aRepositoryThatWantsFilesRefusesDetailsOnlyDeposits() {
        TargetId strict = new TargetId("strict-target");
        assertThatThrownBy(() -> service.create(new DraftInput(strict, record("s1", null), true, true), JANE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Strict Repository does not accept deposits without files");
        assertThat(repo.findActive(strict, record("s1", null).sourceUri(), null)).isEmpty();
    }

    @Test
    void theProfilesNameAndDescriptionDefaultSensibly() {
        assertThat(targets.profile(new TargetId("strict-target")).orElseThrow().name()).isEqualTo("Strict Repository");
        assertThat(targets.profile(TARGET).orElseThrow().metadataOnly()).isTrue();
        assertThat(targets.profile(new TargetId("strict-target")).orElseThrow().metadataOnly()).isFalse();
        assertThat(targets.profile(new TargetId("strict-target")).orElseThrow().fallbackLogin()).isNull();
    }

    // ------------------------------------------------------------------ authorship (plan 7.4)

    static final String N100 = "https://vivo.example.edu/individual/n100";
    static final String N101 = "https://vivo.example.edu/individual/n101"; // no authors in VIVO

    @Test
    void anAuthorMatchedByEmailMayDepositAndTheBasisIsRecorded() {
        Actor li = new Actor("li", "LI@test.invalid", false, "Li Wei", null);
        Deposit d = service.createFromVivo(TARGET, N100, true, false, li);
        assertThat(d.authorizedAs()).isEqualTo("author https://vivo.example.edu/individual/p1");
        assertThat(repo.eventSummaries(d.id())).contains("authorize: - -> - ok");
    }

    @Test
    void anAuthorMatchedByOrcidMayDeposit() {
        Actor smith = new Actor("smith", "jsmith@elsewhere.invalid", false, "John Smith", "0000-0001-5109-370X");
        assertThat(service.createFromVivo(TARGET, N100, true, false, smith).authorizedAs())
                .isEqualTo("author https://vivo.example.edu/individual/p3");
    }

    @Test
    void someoneWhoIsNotAnAuthorIsRefusedBeforeAnythingIsCreated() {
        fake.calls.clear();
        assertThatThrownBy(() -> service.createFromVivo(TARGET, N100, true, false, MALLORY))
                .isInstanceOf(org.shareok.deposit.authz.NotAnAuthorException.class)
                .hasMessageContaining("mallory@test.invalid");
        assertThat(repo.listByDepositor(MALLORY.id())).isEmpty();
        assertThat(fake.calls).as("the repository was not even asked").isEmpty();
        assertThatThrownBy(() -> service.createFromVivo(TARGET, N101, true, true, MALLORY))
                .as("a publication without authors: staff only")
                .isInstanceOf(org.shareok.deposit.authz.NotAnAuthorException.class);
    }

    @Test
    void aProxyMayDepositForThePeopleConfigured() {
        Actor proxy = new Actor("dept-admin", "proxy@test.invalid", false, "Dept Admin", null);
        assertThat(service.createFromVivo(TARGET, N100, true, false, proxy).authorizedAs())
                .isEqualTo("proxy https://vivo.example.edu/individual/p3");
        assertThatThrownBy(() -> service.createFromVivo(TARGET, N101, true, true, proxy))
                .isInstanceOf(org.shareok.deposit.authz.NotAnAuthorException.class);
    }

    @Test
    void libraryStaffMayDepositAnyPublication() {
        assertThat(service.createFromVivo(TARGET, N101, true, true, JANE).authorizedAs()).isEqualTo("staff");
    }

    @Test
    void submitChecksAgainstVivosCurrentAuthors() throws Exception {
        Actor li = new Actor("li", "li@test.invalid", false, "Li Wei", null);
        Deposit d = service.createFromVivo(TARGET, N100, true, false, li);
        service.addFile(d.id(), "p.pdf", new ByteArrayInputStream("%PDF-1.4 li".getBytes(StandardCharsets.US_ASCII)), li);
        org.apache.jena.rdf.model.Resource em1 = vivo.model.createResource("https://vivo.example.edu/individual/em1");
        org.apache.jena.rdf.model.Property email = vivo.model.createProperty("http://www.w3.org/2006/vcard/ns#email");
        List<org.apache.jena.rdf.model.Statement> was = vivo.model.listStatements(em1, email,
                (org.apache.jena.rdf.model.RDFNode) null).toList();
        vivo.model.remove(was); // Li's email taken off their VIVO profile while the draft waited
        try {
            assertThatThrownBy(() -> service.submit(d.id(), li))
                    .isInstanceOf(org.shareok.deposit.authz.NotAnAuthorException.class);
            assertThat(fake.calls).doesNotContain("CREATE");
            assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.DRAFT);
        } finally {
            vivo.model.add(was);
        }
        assertThat(service.submit(d.id(), li).state()).isEqualTo(DepositState.SUBMITTED);
    }

    // ---- one sender at a time, lost answers, and validation of what is actually sent

    /** A deposit left VALIDATED, as by a submit that passed validation and was then stopped. */
    private Deposit validatedButNotSent(String n) throws Exception {
        Deposit d = draftWithFile(n, null);
        repo.pauseTarget(TARGET, "test", "test");
        assertThatThrownBy(() -> service.submit(d.id(), JANE)).isInstanceOf(TargetPausedException.class);
        repo.resumeTarget(TARGET, "test");
        assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.VALIDATED);
        return d;
    }

    @Test
    void aSecondSubmitWhileOneIsSendingIsRefusedAndCreatesNothing() throws Exception {
        Deposit d = validatedButNotSent("c1");
        UUID other = repo.claimSending(d.id(), Duration.ofMinutes(10)).orElseThrow(); // the submit in flight
        assertThatThrownBy(() -> service.submit(d.id(), JANE)).isInstanceOf(ConcurrentChangeException.class)
                .hasMessageContaining("being sent");
        assertThat(fake.calls).doesNotContain("CREATE");
        assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.VALIDATED);

        repo.releaseSending(d.id(), other);
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(fake.created).hasSize(1);
        assertThat(repo.claimSending(d.id(), Duration.ofMinutes(1))).as("claim released after sending").isPresent();
    }

    @Test
    void twoSubmitsAtOnceCreateOneItem() throws Exception {
        Deposit d = validatedButNotSent("c2");
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.Callable<Object> submit = () -> {
            go.await();
            try {
                return service.submit(d.id(), JANE).state();
            } catch (ConcurrentChangeException | IllegalTransitionException e) {
                return e;
            }
        };
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var a = pool.submit(submit);
            var b = pool.submit(submit);
            go.countDown();
            a.get();
            b.get();
        }
        assertThat(fake.created).hasSize(1);
        assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.SUBMITTED);
    }

    @Test
    void anExpiredClaimOfADeadSenderIsTakenOver() throws Exception {
        Deposit d = validatedButNotSent("c3");
        repo.claimSending(d.id(), Duration.ZERO).orElseThrow();
        Thread.sleep(50);
        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.SUBMITTED);
    }

    @Test
    void unexpectedErrorAfterTheEntryLandedIsRecordedAndReconciledNotCreatedTwice() throws Exception {
        Deposit d = draftWithFile("c4", null);
        fake.crashAfterCreate = new IllegalStateException("unreadable answer");
        Deposit failed = service.submit(d.id(), JANE);
        assertThat(failed.state()).isEqualTo(DepositState.FAILED_RETRYABLE);
        assertThat(failed.attempts()).isEqualTo(1);
        assertThat(failed.lastErrorClass()).isEqualTo("AMBIGUOUS");

        assertThat(service.retry(d.id(), Actor.WORKER).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(fake.created).hasSize(1);
        assertThat(repo.eventSummaries(d.id())).contains("reconcile entry: VALIDATED -> ENTRY_CREATED ok");
    }

    @Test
    void anEntryAttemptThatLeftNoFailureIsStillReconciledOnResubmit() throws Exception {
        Deposit d = draftWithFile("c5", null);
        // the one kind of exception advance() passes on: the deposit stays VALIDATED with no failure counted
        fake.crashAfterCreate = new ConcurrentChangeException("simulated loss of the answer");
        assertThatThrownBy(() -> service.submit(d.id(), JANE)).isInstanceOf(ConcurrentChangeException.class);
        Deposit left = repo.get(d.id());
        assertThat(left.state()).isEqualTo(DepositState.VALIDATED);
        assertThat(left.attempts()).isZero();

        assertThat(service.submit(d.id(), JANE).state()).isEqualTo(DepositState.SUBMITTED);
        assertThat(fake.created).hasSize(1);
    }

    @Test
    void removingAFileAfterValidationMeansSubmitValidatesAgain() throws Exception {
        Deposit d = validatedButNotSent("c6");
        service.removeFile(d.id(), repo.files(d.id()).get(0).id(), JANE);
        assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.DRAFT);
        assertThatThrownBy(() -> service.submit(d.id(), JANE)).isInstanceOf(ValidationFailedException.class);
        assertThat(fake.calls).doesNotContain("CREATE");
    }

    @Test
    void aValidatedDepositThatIsNoLongerValidGoesBackToDraftOnSubmit() throws Exception {
        Deposit d = validatedButNotSent("c7");
        // behind the service's back, as any path that forgets to un-validate would
        new JdbcTemplate(dataSource).update("DELETE FROM deposit_file WHERE deposit_id = ?", d.id());
        assertThatThrownBy(() -> service.submit(d.id(), JANE)).isInstanceOf(ValidationFailedException.class);
        assertThat(repo.get(d.id()).state()).isEqualTo(DepositState.DRAFT);
        assertThat(fake.calls).doesNotContain("CREATE");
    }
}
