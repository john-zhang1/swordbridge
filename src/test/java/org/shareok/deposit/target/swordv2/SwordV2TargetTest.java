package org.shareok.deposit.target.swordv2;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.shareok.deposit.credentials.Credentials;
import org.shareok.deposit.target.DepositHandle;
import org.shareok.deposit.target.DepositRequest;
import org.shareok.deposit.target.DepositStatus.RemoteState;
import org.shareok.deposit.target.DepositTargetException;
import org.shareok.deposit.target.ErrorClass;
import org.shareok.deposit.target.StagedFile;
import org.shareok.deposit.target.TargetMetadata;
import org.shareok.deposit.target.TargetProfile;
import org.shareok.deposit.target.dspace.DSpaceSwordV2Target;

@WireMockTest
class SwordV2TargetTest {

    private static final String USER = "svc@test.invalid";
    private static final String PASSWORD = "s3cret-Pass-Value";
    private static final String DEPOSITOR = "jane@test.invalid";

    private String base;
    private DSpaceSwordV2Target target;
    private DepositHandle handle;

    @BeforeEach
    void setUp(WireMockRuntimeInfo wm) {
        base = wm.getHttpBaseUrl();
        TargetProfile p = new TargetProfile("test-target", "dspace-swordv2", URI.create(base + "/sd"), "file:unused",
                true, null, 10, Map.of("default", URI.create(base + "/col/1")), "dspace-dc", Duration.ofSeconds(2),
                URI.create(base + "/api"), "https://hdl.handle.net/", null, null, null, false);
        target = new DSpaceSwordV2Target(p, ref -> new Credentials(USER, PASSWORD),
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(), Clock.systemUTC());
        handle = new DepositHandle(URI.create(base + "/edit/1"), URI.create(base + "/em/1"),
                URI.create(base + "/statement/1.rdf"));
    }

    private void serviceDocument(int status) {
        String sd = """
                <service xmlns="http://www.w3.org/2007/app" xmlns:atom="http://www.w3.org/2005/Atom"
                         xmlns:sword="http://purl.org/net/sword/terms/"><workspace>
                  <collection href="%s/col/1"><atom:title>C</atom:title>
                    <sword:acceptPackaging>http://purl.org/net/sword/package/Binary</sword:acceptPackaging>
                    <sword:mediation>true</sword:mediation></collection></workspace></service>""".formatted(base);
        stubFor(get("/sd").willReturn(aResponse().withStatus(status).withBody(status == 200 ? sd : "")));
    }

    private String receipt() {
        return """
                <entry xmlns="http://www.w3.org/2005/Atom">
                  <link rel="edit" href="%1$s/edit/1"/>
                  <link rel="edit-media" type="application/zip" href="%1$s/em/1"/>
                  <link rel="edit-media" type="application/atom+xml; type=feed" href="%1$s/em/1.atom"/>
                  <link rel="http://purl.org/net/sword/terms/statement" type="application/rdf+xml" href="%1$s/statement/1.rdf"/>
                </entry>""".formatted(base);
    }

    private DepositRequest request() {
        return new DepositRequest(URI.create(base + "/col/1"), new TargetMetadata(List.of(
                new TargetMetadata.Field(TargetMetadata.DCTERMS, "title", "T"),
                new TargetMetadata.Field(TargetMetadata.DCTERMS, "creator", "Depositor, Jane"))), "slug-123", DEPOSITOR);
    }

    @Test
    void createSendsTheSwordHeaders() {
        serviceDocument(200);
        stubFor(post("/col/1").willReturn(aResponse().withStatus(201).withBody(receipt())));

        DepositHandle h = target.createDeposit(request());

        assertThat(h).isEqualTo(handle);
        verify(postRequestedFor(urlEqualTo("/col/1"))
                .withHeader("In-Progress", equalTo("true"))
                .withHeader("On-Behalf-Of", equalTo(DEPOSITOR))
                .withHeader("Slug", equalTo("slug-123"))
                .withHeader("Content-Type", containing("application/atom+xml;type=entry"))
                .withBasicAuth(new com.github.tomakehurst.wiremock.client.BasicCredentials(USER, PASSWORD))
                .withRequestBody(containing("<dcterms:creator>Depositor, Jane</dcterms:creator>")));
    }

    @Test
    void addFileSendsChecksumPackagingAndName(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("x");
        Files.writeString(f, "%PDF-1.4 test");
        stubFor(post("/em/1").willReturn(aResponse().withStatus(201)));
        target.addFile(handle, new StagedFile("é.pdf", "application/pdf", 13, "abc123", f), DEPOSITOR);
        verify(postRequestedFor(urlEqualTo("/em/1"))
                .withHeader("Content-MD5", equalTo("abc123"))
                .withHeader("Packaging", equalTo("http://purl.org/net/sword/package/Binary"))
                .withHeader("Content-Disposition", equalTo("attachment; filename=\"%C3%A9.pdf\""))
                .withHeader("Content-Type", equalTo("application/pdf"))
                .withRequestBody(equalTo("%PDF-1.4 test")));
    }

    @Test
    void completeSetsInProgressFalse() {
        stubFor(post("/edit/1").willReturn(aResponse().withStatus(200)));
        target.complete(handle, DEPOSITOR);
        verify(postRequestedFor(urlEqualTo("/edit/1")).withHeader("In-Progress", equalTo("false")));
    }

    @Test
    void everyCallIsReportedWithItsStatusForTheRequestMetrics() {
        List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        target.observeRequests((op, status, nanos) -> seen.add(op + " " + status + (nanos > 0 ? "" : " no-time")));
        stubFor(post("/edit/1").willReturn(aResponse().withStatus(200)));
        target.complete(handle, DEPOSITOR);
        stubFor(post("/edit/1").willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        assertThatThrownBy(() -> target.complete(handle, DEPOSITOR)).isInstanceOf(DepositTargetException.class);
        stubFor(post("/edit/1").willReturn(aResponse().withStatus(401)));
        assertThatThrownBy(() -> target.complete(handle, DEPOSITOR)).isInstanceOf(DepositTargetException.class);
        assertThat(seen).startsWith("complete 200", "complete io_error").contains("complete 401");
    }

    @Test
    void statusReadsOreAndMapsDSpaceStates() {
        stubFor(get("/statement/1.rdf").willReturn(aResponse().withStatus(200)
                .withBody(SwordV2ParsingTest.fixture("statement.rdf"))));
        var s = target.status(handle, DEPOSITOR);
        assertThat(s.state()).isEqualTo(RemoteState.IN_REVIEW);
        assertThat(s.fileNames()).containsExactly("spike-article.pdf");
        assertThat(s.identifier()).isNull();
    }

    @Test
    void archivedStatusReadsTheHandleFromTheReceipt() {
        String rdf = new String(SwordV2ParsingTest.fixture("statement.rdf"), StandardCharsets.UTF_8)
                .replace("state/inreview", "state/archived");
        stubFor(get("/statement/1.rdf").willReturn(aResponse().withStatus(200).withBody(rdf)));
        stubFor(get("/edit/1").willReturn(aResponse().withStatus(200).withBody(
                "<entry xmlns=\"http://www.w3.org/2005/Atom\"><link rel=\"alternate\" "
                        + "href=\"https://shareok.org/handle/11244/344001\"/></entry>")));
        var s = target.status(handle, DEPOSITOR);
        assertThat(s.state()).isEqualTo(RemoteState.ARCHIVED);
        assertThat(s.identifier()).isEqualTo("11244/344001");
    }

    @Test
    void statusOfDeletedDepositIsGone() {
        serviceDocument(200);
        stubFor(get("/statement/1.rdf").willReturn(aResponse().withStatus(404)));
        assertThat(target.status(handle, DEPOSITOR).state()).isEqualTo(RemoteState.GONE);
    }

    @Test
    void a404WhileSwordItselfIsNotAnsweringIsNotGone() {
        // SWORD switched off or still starting: every IRI is a 404, the service document included
        serviceDocument(404);
        stubFor(get("/statement/1.rdf").willReturn(aResponse().withStatus(404)));
        assertThatThrownBy(() -> target.status(handle, DEPOSITOR))
                .isInstanceOfSatisfying(DepositTargetException.class,
                        e -> assertThat(e.errorClass()).isEqualTo(ErrorClass.RETRYABLE));
        stubFor(delete("/edit/1").willReturn(aResponse().withStatus(404)));
        assertThatThrownBy(() -> target.withdraw(handle, DEPOSITOR))
                .isInstanceOfSatisfying(DepositTargetException.class,
                        e -> assertThat(e.errorClass()).isEqualTo(ErrorClass.RETRYABLE));
    }

    @Test
    void a404WhileTheCredentialIsRefusedPausesInsteadOfReadingGone() {
        serviceDocument(403);
        stubFor(get("/statement/1.rdf").willReturn(aResponse().withStatus(404)));
        assertThatThrownBy(() -> target.status(handle, DEPOSITOR))
                .isInstanceOfSatisfying(DepositTargetException.class,
                        e -> assertThat(e.errorClass()).isEqualTo(ErrorClass.CONFIGURATION));
    }

    @Test
    void withdrawIsIdempotent() {
        serviceDocument(200);
        stubFor(delete("/edit/1").willReturn(aResponse().withStatus(404)));
        target.withdraw(handle, DEPOSITOR);
        stubFor(delete("/edit/1").willReturn(aResponse().withStatus(204)));
        target.withdraw(handle, DEPOSITOR);
    }

    // ------------------------------------------------------------ error classes (as DSpace 9.2 answers)

    private ErrorClass classOf(Runnable r) {
        try {
            r.run();
        } catch (DepositTargetException e) {
            assertThat(e.getMessage()).doesNotContain(PASSWORD);
            return e.errorClass();
        }
        throw new AssertionError("expected a DepositTargetException");
    }

    @Test
    void forbiddenWithWorkingCredentialIsTheDepositorsProblem() {
        serviceDocument(200);
        stubFor(post("/edit/1").willReturn(aResponse().withStatus(403)));
        assertThat(classOf(() -> target.complete(handle, DEPOSITOR))).isEqualTo(ErrorClass.AUTHORIZATION);
    }

    @Test
    void forbiddenEverywhereMeansTheServiceCredentialIsBad() {
        // DSpace 9.2 answers a wrong password with 403, not 401.
        serviceDocument(403);
        stubFor(post("/edit/1").willReturn(aResponse().withStatus(403)));
        assertThat(classOf(() -> target.complete(handle, DEPOSITOR))).isEqualTo(ErrorClass.CONFIGURATION);
        assertThat(classOf(target::describe)).isEqualTo(ErrorClass.CONFIGURATION);
    }

    @Test
    void serverErrorIsAmbiguous() {
        stubFor(post("/edit/1").willReturn(aResponse().withStatus(500).withBody("{\"status\":500}")));
        assertThat(classOf(() -> target.complete(handle, DEPOSITOR))).isEqualTo(ErrorClass.AMBIGUOUS);
    }

    @Test
    void transientFailuresAreRetryable() {
        stubFor(post("/edit/1").willReturn(aResponse().withStatus(503)));
        assertThat(classOf(() -> target.complete(handle, DEPOSITOR))).isEqualTo(ErrorClass.RETRYABLE);
        stubFor(post("/edit/1").willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        assertThat(classOf(() -> target.complete(handle, DEPOSITOR))).isEqualTo(ErrorClass.RETRYABLE);
        stubFor(post("/edit/1").willReturn(aResponse().withStatus(200).withFixedDelay(3000)));
        assertThat(classOf(() -> target.complete(handle, DEPOSITOR))).isEqualTo(ErrorClass.RETRYABLE);
    }

    @Test
    void otherClientErrorsArePermanent() {
        stubFor(post("/edit/1").willReturn(aResponse().withStatus(413)));
        assertThat(classOf(() -> target.complete(handle, DEPOSITOR))).isEqualTo(ErrorClass.PERMANENT);
        stubFor(post("/edit/1").willReturn(aResponse().withStatus(415)));
        assertThat(classOf(() -> target.complete(handle, DEPOSITOR))).isEqualTo(ErrorClass.PERMANENT);
    }

    @Test
    void unauthorizedIsConfiguration() {
        stubFor(post("/edit/1").willReturn(aResponse().withStatus(401)));
        assertThat(classOf(() -> target.complete(handle, DEPOSITOR))).isEqualTo(ErrorClass.CONFIGURATION);
    }

    private String receiptWithDoi(int n, String title, String doi) {
        return """
                <entry xmlns="http://www.w3.org/2005/Atom" xmlns:dcterms="http://purl.org/dc/terms/">
                  <title>%2$s</title>
                  <link rel="edit" href="%1$s/edit/%3$d"/>
                  <link rel="edit-media" href="%1$s/em/%3$d"/>
                  <link rel="http://purl.org/net/sword/terms/statement" type="application/rdf+xml" href="%1$s/statement/%3$d.rdf"/>
                  <dcterms:title>%2$s</dcterms:title>
                  <dcterms:identifier>%4$s</dcterms:identifier>
                </entry>""".formatted(base, title, n, doi);
    }

    private void statementIn(int n, String state) {
        String rdf = new String(SwordV2ParsingTest.fixture("statement.rdf"), StandardCharsets.UTF_8)
                .replace("state/inreview", "state/" + state);
        stubFor(get("/statement/" + n + ".rdf").willReturn(aResponse().withStatus(200).withBody(rdf)));
    }

    @Test
    void theDepositorsOwnItemsAreSearchedForTheDoiInAnyState() {
        StringBuilder feed = new StringBuilder("<feed xmlns=\"http://www.w3.org/2005/Atom\">");
        for (int n = 1; n <= 4; n++) {
            feed.append("<entry><id>").append(base).append("/edit/").append(n).append("</id><title>t</title></entry>");
        }
        stubFor(get("/col/1").withHeader("On-Behalf-Of", equalTo(DEPOSITOR))
                .willReturn(aResponse().withStatus(200).withBody(feed.append("</feed>").toString())));
        stubFor(get("/edit/1").willReturn(aResponse().withStatus(200).withBody(receiptWithDoi(1, "In review", "10.1234/ABC"))));
        stubFor(get("/edit/2").willReturn(aResponse().withStatus(200)
                .withBody(receiptWithDoi(2, "Withdrawn", "https://doi.org/10.1234/abc"))));
        stubFor(get("/edit/3").willReturn(aResponse().withStatus(200).withBody(receiptWithDoi(3, "Other", "10.9/zzz"))));
        stubFor(get("/edit/4").willReturn(aResponse().withStatus(200).withBody(receiptWithDoi(4, "Itself", "10.1234/abc"))));
        statementIn(1, "inreview");
        statementIn(2, "withdrawn");

        List<org.shareok.deposit.target.DoiLookup.ExistingItem> found = target.findDepositorItemsByDoi(
                "doi:10.1234/abc", DEPOSITOR, List.of(URI.create(base + "/col/1")),
                java.util.Set.of(URI.create(base + "/edit/4")), false);

        assertThat(found).singleElement().satisfies(e -> {
            assertThat(e.title()).isEqualTo("In review");
            assertThat(e.state()).isEqualTo(org.shareok.deposit.target.DepositStatus.RemoteState.IN_REVIEW);
            assertThat(e.url()).as("not published, so no link").isNull();
        });
        verify(0, getRequestedFor(urlEqualTo("/statement/3.rdf")));
        verify(0, getRequestedFor(urlEqualTo("/statement/4.rdf")));
    }

    private void depositorHas(int items) {
        StringBuilder feed = new StringBuilder("<feed xmlns=\"http://www.w3.org/2005/Atom\">");
        for (int n = 1; n <= items; n++) {
            feed.append("<entry><id>").append(base).append("/edit/").append(n).append("</id><title>t</title></entry>");
        }
        stubFor(get("/col/1").withHeader("On-Behalf-Of", equalTo(DEPOSITOR))
                .willReturn(aResponse().withStatus(200).withBody(feed.append("</feed>").toString())));
        stubFor(get(urlPathMatching("/edit/\\d+")).willReturn(aResponse().withStatus(200)
                .withBody(receiptWithDoi(9999, "Some other work", "10.9/zzz"))));
    }

    @Test
    void theCheckBeforeSendingReadsEveryItemWhereTheDraftCheckStopsEarly() {
        int last = org.shareok.deposit.target.dspace.DSpaceSwordV2Target.MAX_RECEIPTS + 1;
        depositorHas(last);
        stubFor(get("/edit/" + last).willReturn(aResponse().withStatus(200)
                .withBody(receiptWithDoi(last, "The duplicate, last in the list", "10.1234/abc"))));
        statementIn(last, "inreview");
        List<URI> col = List.of(URI.create(base + "/col/1"));

        assertThat(target.findDepositorItemsByDoi("10.1234/abc", DEPOSITOR, col, java.util.Set.of(), false))
                .as("draft check: quick, may miss it").isEmpty();
        assertThat(target.findDepositorItemsByDoi("10.1234/abc", DEPOSITOR, col, java.util.Set.of(), true))
                .singleElement().satisfies(e -> assertThat(e.title()).isEqualTo("The duplicate, last in the list"));
    }

    @Test
    void theCheckBeforeSendingFailsRatherThanAnswerFromPartOfTheItems() {
        depositorHas(org.shareok.deposit.target.dspace.DSpaceSwordV2Target.MAX_RECEIPTS_EXHAUSTIVE + 1);
        assertThatThrownBy(() -> target.findDepositorItemsByDoi("10.1234/abc", DEPOSITOR,
                List.of(URI.create(base + "/col/1")), java.util.Set.of(), true))
                .isInstanceOfSatisfying(DepositTargetException.class,
                        e -> assertThat(e.errorClass()).isEqualTo(ErrorClass.PERMANENT));
        verify(0, getRequestedFor(urlPathMatching("/edit/\\d+")));
    }

    @Test
    void anUnreadableCredentialPausesTheTarget() {
        TargetProfile p = new TargetProfile("test-target", "dspace-swordv2", URI.create(base + "/sd"), "file:unused",
                true, null, 10, Map.of("default", URI.create(base + "/col/1")), "dspace-dc", Duration.ofSeconds(2),
                URI.create(base + "/api"), "https://hdl.handle.net/", null, null, null, false);
        DSpaceSwordV2Target t = new DSpaceSwordV2Target(p, ref -> {
            throw new org.shareok.deposit.credentials.CredentialException("no such file");
        }, HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(), Clock.systemUTC());
        assertThat(classOf(() -> t.complete(handle, DEPOSITOR))).isEqualTo(ErrorClass.CONFIGURATION);
        verify(0, postRequestedFor(urlEqualTo("/edit/1")));
    }

    @Test
    void refusesPackagingTheCollectionDoesNotAdvertise() {
        String sd = """
                <service xmlns="http://www.w3.org/2007/app" xmlns:sword="http://purl.org/net/sword/terms/">
                <workspace><collection href="%s/col/1">
                <sword:acceptPackaging>http://purl.org/net/sword/package/SimpleZip</sword:acceptPackaging>
                <sword:mediation>true</sword:mediation></collection></workspace></service>""".formatted(base);
        stubFor(get("/sd").willReturn(aResponse().withStatus(200).withBody(sd)));
        assertThat(classOf(() -> target.createDeposit(request()))).isEqualTo(ErrorClass.CONFIGURATION);
        verify(0, postRequestedFor(urlEqualTo("/col/1")));
    }

    @Test
    void describeForADepositorWithRightsListsTheirCollections() {
        stubFor(get("/sd").withHeader("On-Behalf-Of", equalTo(DEPOSITOR)).willReturn(aResponse().withStatus(200).withBody("""
                <service xmlns="http://www.w3.org/2007/app" xmlns:atom="http://www.w3.org/2005/Atom"><workspace>
                  <collection href="%1$s/col/1"><atom:title>One</atom:title></collection>
                  <collection href="%1$s/col/2"><atom:title>Two</atom:title></collection></workspace></service>"""
                .formatted(base))));
        assertThat(target.describeFor(DEPOSITOR).orElseThrow().collections())
                .extracting(c -> c.title()).containsExactly("One", "Two");
    }

    @Test
    void describeForAnUnknownDepositorIsEmpty() {
        // DSpace 9.2: 403 with On-Behalf-Of an unknown user, 200 without it.
        stubFor(get("/sd").withHeader("On-Behalf-Of", equalTo("nobody@x")).willReturn(aResponse().withStatus(403)));
        stubFor(get("/sd").withHeader("On-Behalf-Of", absent()).willReturn(aResponse().withStatus(200)
                .withBody("<service xmlns=\"http://www.w3.org/2007/app\"/>")));
        assertThat(target.describeFor("nobody@x")).isEmpty();
    }

    @Test
    void describeForWithABadServiceCredentialIsConfiguration() {
        stubFor(get("/sd").willReturn(aResponse().withStatus(403)));
        assertThat(classOf(() -> target.describeFor("nobody@x"))).isEqualTo(ErrorClass.CONFIGURATION);
    }

    @Test
    void serviceDocumentIsCached() {
        serviceDocument(200);
        target.describe();
        target.describe();
        verify(1, getRequestedFor(urlEqualTo("/sd")));
    }

    @Test
    void anUnreadableAnswerIsAmbiguousNotAnUnclassifiedError() {
        // e.g. a receipt cut short after a 201: the item may exist, so the caller must reconcile
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> SwordV2Target.parseReceipt("<entry xmlns='http://www.w3.org/2005/Atom'><link".getBytes()))
                .isInstanceOfSatisfying(org.shareok.deposit.target.DepositTargetException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.errorClass())
                                .isEqualTo(org.shareok.deposit.target.ErrorClass.AMBIGUOUS));
    }
}
