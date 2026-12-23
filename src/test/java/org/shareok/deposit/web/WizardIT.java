package org.shareok.deposit.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.shareok.deposit.service.DepositRepository;
import org.shareok.deposit.service.ItDatabaseGuardAccess;
import org.shareok.deposit.service.FakeTargetAccess;
import org.shareok.deposit.vivo.JenaSparqlClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Walks the deposit wizard page by page against the real schema, a scripted repository and the
 * VIVO-shaped fixture. Every page passes {@link #structure}.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("it")
@TestPropertySource(properties = {"deposit.targets.location=classpath:it-targets/*.yaml",
        "deposit.vivo.namespace=https://vivo.example.edu/individual/",
        "deposit.fallback-repository-login=fallback@test.invalid"})
class WizardIT {

    static final String NS = "https://vivo.example.edu/individual/";

    @TestConfiguration
    static class Beans {
        @Bean
        org.shareok.deposit.service.FakeDepositTarget fakeTarget() {
            return FakeTargetAccess.newFakeTarget();
        }

        @Bean
        JenaSparqlClient vivo() {
            return new JenaSparqlClient("/fixtures/vivo-sample.ttl");
        }
    }

    @Autowired MockMvc mvc;
    @Autowired DataSource dataSource;
    @Autowired DepositRepository repo;
    @Autowired org.shareok.deposit.service.FakeDepositTarget fake;

    MockHttpSession session;

    @BeforeEach
    void clean() {
        ItDatabaseGuardAccess.wipe(dataSource);
        FakeTargetAccess.resetTarget(fake);
        session = new MockHttpSession();
    }

    // ------------------------------------------------------------------ helpers

    private MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b) {
        return b.with(httpBasic("it-user", "it-pass")).session(session);
    }

    private Document page(MockHttpServletRequestBuilder b, int expectedStatus) throws Exception {
        MvcResult r = mvc.perform(as(b)).andExpect(status().is(expectedStatus)).andReturn();
        Document doc = Jsoup.parse(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        structure(doc);
        return doc;
    }

    private String redirect(MockHttpServletRequestBuilder b) throws Exception {
        MvcResult r = mvc.perform(as(b).with(csrf())).andExpect(status().is3xxRedirection()).andReturn();
        lastFlash = r.getFlashMap();
        return r.getResponse().getRedirectedUrl();
    }

    private org.springframework.web.servlet.FlashMap lastFlash = new org.springframework.web.servlet.FlashMap();

    private Document follow(String url) throws Exception {
        String path = url.contains("#") ? url.substring(0, url.indexOf('#')) : url;
        MockHttpServletRequestBuilder b = get(path);
        if (lastFlash != null && !lastFlash.isEmpty()) {
            b.flashAttrs(lastFlash);
        }
        return page(b, 200);
    }

    /** Structural accessibility checks every page must pass. */
    static void structure(Document d) {
        assertThat(d.select("html").attr("lang")).isEqualTo("en");
        assertThat(d.title()).isNotBlank().containsPattern(" – Deposit to \\S");
        assertThat(d.select("h1")).as("exactly one h1").hasSize(1);
        assertThat(d.select("main#main")).hasSize(1);
        assertThat(d.select("a.skip-link[href=#main]")).hasSize(1);
        Set<String> ids = new HashSet<>();
        for (Element e : d.select("[id]")) {
            assertThat(ids.add(e.id())).as("duplicate id " + e.id()).isTrue();
        }
        for (Element c : d.select("input:not([type=hidden]):not([type=submit]), textarea, select")) {
            boolean labelled = !c.id().isEmpty() && !d.select("label[for=" + c.id() + "]").isEmpty()
                    || c.hasAttr("aria-label") || c.hasAttr("aria-hidden");
            assertThat(labelled).as("form control without a label: " + c).isTrue();
        }
        for (Element e : d.select("[aria-describedby]")) {
            for (String ref : e.attr("aria-describedby").split("\\s+")) {
                assertThat(d.getElementById(ref)).as("aria-describedby target #" + ref + " of " + e.tagName()).isNotNull();
            }
        }
        for (Element b : d.select("button, a[href]")) {
            assertThat(b.text().isBlank() && !b.hasAttr("aria-label")).as("no accessible name: " + b).isFalse();
        }
    }

    private static List<String> summaryLinks(Document d) {
        return d.select(".error-summary a").eachAttr("href");
    }

    private UUID start(String publication) throws Exception {
        String to = redirect(post("/deposit/start").param("publication", NS + publication));
        assertThat(to).matches("/deposit/[0-9a-f-]{36}/details");
        return UUID.fromString(to.split("/")[2]);
    }

    // ------------------------------------------------------------------ the walk

    @Test
    void walksTheWholeWizardToSubmission() throws Exception {
        Document startPage = page(get("/deposit/start").param("publication", NS + "n100"), 200);
        assertThat(startPage.title()).isEqualTo("Start a deposit – Deposit to SHAREOK");
        assertThat(startPage.text()).contains("Quantum dots in soil").contains("Depositor, Jane Q.; 李, 伟");
        UUID id = start("n100");

        // ---- step 1: details (pre-filled from VIVO), errors, then valid
        Document details = page(get("/deposit/" + id + "/details"), 200);
        assertThat(details.title()).isEqualTo("Step 1 of 5: Publication details – Deposit to SHAREOK");
        assertThat(details.select("#title").val()).isEqualTo("Quantum dots in soil");
        assertThat(details.select("[aria-current=step]").text()).isEqualTo("1. Publication details");
        assertThat(details.select(".error-summary")).isEmpty();

        Document bad = page(post("/deposit/" + id + "/details").with(csrf()).param("title", " ")
                .param("issued", "15/03/2026").param("doi", "not-a-doi"), 200);
        assertThat(bad.title()).startsWith("Error: Step 1 of 5");
        assertThat(summaryLinks(bad)).containsExactly("#title", "#issued", "#doi");
        assertThat(bad.select(".error-summary").attr("autofocus")).isNotNull();
        assertThat(bad.select(".error-summary").hasAttr("autofocus")).isTrue();
        assertThat(bad.select("#issued").attr("aria-invalid")).isEqualTo("true");
        assertThat(bad.select("#issued").attr("aria-describedby")).isEqualTo("issued-hint issued-error");
        assertThat(bad.select("#issued").val()).as("what was typed is shown again").isEqualTo("15/03/2026");
        assertThat(repo.get(id).record().issued()).as("saved even with errors").isEqualTo("15/03/2026");

        assertThat(details.select("#volume").val()).as("citation parts from VIVO").isEqualTo("12");
        assertThat(details.select("#pageEnd").val()).isEqualTo("67");
        String to = redirect(post("/deposit/" + id + "/details").param("title", "Quantum dots in soil")
                .param("issued", "2026-03").param("doi", "10.1234/QD.2026.7").param("venue", "Journal of Soil Physics")
                .param("abstractText", "We measure.").param("subjects", "soil\nquantum dots\nsoil\n")
                .param("volume", "12").param("issue", "3").param("pageStart", "45").param("pageEnd", "68"));
        assertThat(to).isEqualTo("/deposit/" + id + "/authors");
        assertThat(repo.get(id).record().subjects()).containsExactly("soil", "quantum dots");
        assertThat(repo.get(id).record().pageEnd()).isEqualTo("68");

        // ---- step 2: authors (5 from VIVO), reorder, add, errors, valid
        Document authors = follow(to);
        assertThat(authors.select("fieldset.fieldset[id^=author-]")).hasSize(5);
        assertThat(authors.select("#family-2").val()).isEqualTo("李");
        assertThat(authors.select("button[value=up-1]").text()).isEqualTo("Move up author 2");
        assertThat(authors.select("button[value=up-0]")).as("first author cannot move up").isEmpty();
        assertThat(authors.select("main form button[type=submit]").first().attr("value"))
                .as("Enter in a field must save, not move an author").isEqualTo("save");

        String moved = redirect(authorsForm(id, "down-0", repo.get(id).record().contributors()));
        assertThat(moved).isEqualTo("/deposit/" + id + "/authors#author-2");
        assertThat(repo.get(id).record().contributors().get(0).familyName()).isEqualTo("李");
        assertThat(follow(moved).select("#family-1").val()).isEqualTo("李");

        redirect(authorsForm(id, "add", repo.get(id).record().contributors()));
        assertThat(follow("/deposit/" + id + "/authors").select("fieldset.fieldset[id^=author-]"))
                .as("the new blank row survives the redirect").hasSize(6);

        var cs = repo.get(id).record().contributors();
        Document authorErrors = page(post("/deposit/" + id + "/authors").with(csrf())
                .param("family", cs.get(0).familyName(), "", "Smith").param("given", "", "Only given", "John")
                .param("orcid", "", "", "123").param("action", "save"), 200);
        assertThat(summaryLinks(authorErrors)).containsExactly("#family-2", "#orcid-3");

        to = redirect(authorsForm(id, "save", cs));
        assertThat(to).isEqualTo("/deposit/" + id + "/files");

        // ---- step 3: files (an upload, a refused upload), continue
        Document files = follow(to);
        assertThat(files.select("#file").attr("aria-describedby")).isEqualTo("file-hint");
        String up = redirect(multipart("/deposit/" + id + "/files")
                .file(new MockMultipartFile("file", "quantum-dots.pdf", "application/pdf", "%PDF-1.4 x".getBytes())));
        assertThat(lastFlash.get("statusMessage")).isEqualTo("quantum-dots.pdf uploaded.");
        Document afterUpload = follow(up);
        assertThat(afterUpload.select("[role=status]").text()).contains("quantum-dots.pdf uploaded");
        assertThat(afterUpload.select(".file-list__name").eachText()).containsExactly("quantum-dots.pdf");
        assertThat(afterUpload.select(".file-list button").text()).isEqualTo("Remove quantum-dots.pdf");

        Document refused = page(multipart("/deposit/" + id + "/files")
                .file(new MockMultipartFile("file", "run.exe", "application/octet-stream", new byte[]{1, 2}))
                .with(csrf()), 200);
        assertThat(summaryLinks(refused)).containsExactly("#file");
        assertThat(refused.select("#file-error").text()).contains("not accepted");

        to = redirect(post("/deposit/" + id + "/files/continue"));
        assertThat(to).isEqualTo("/deposit/" + id + "/rights");

        // ---- step 4: rights, errors then valid
        Document rightsErrors = page(post("/deposit/" + id + "/rights").with(csrf()), 200);
        assertThat(summaryLinks(rightsErrors)).containsExactly("#licence-cc-by", "#rightsAttested");
        assertThat(rightsErrors.select("input[name=licence]")).hasSize(4);
        to = redirect(post("/deposit/" + id + "/rights").param("licence", "cc-by").param("rightsAttested", "true"));
        assertThat(to).isEqualTo("/deposit/" + id + "/review");
        assertThat(repo.get(id).record().rights()).isEqualTo("CC BY 4.0");

        // ---- step 5: review and submit
        Document review = follow(to);
        assertThat(review.select(".notice")).as("nothing left to fix").isEmpty();
        assertThat(review.select(".summary").text()).contains("Quantum dots in soil").contains("CC BY 4.0").contains("Confirmed")
                .contains("Volume 12, issue 3, pages 45–68").as("authors and licence saves kept the citation parts");
        assertThat(review.select("a[href$=#doi]").text()).isEqualTo("Change DOI");
        to = redirect(post("/deposit/" + id + "/submit"));
        assertThat(to).isEqualTo("/deposit/" + id);
        // DOI looked up at creation, when the corrected DOI was saved, and again on submit; not on
        // every save of the other steps.
        assertThat(fake.callsView()).containsExactly("DOI", "DOI", "DOI", "CREATE", "ADD_FILE", "COMPLETE");

        Document status = follow(to);
        assertThat(status.select(".panel__state").text()).isEqualTo("With library staff for review");
        assertThat(status.title()).isEqualTo("Deposit status: Quantum dots in soil – Deposit to SHAREOK");
        mvc.perform(as(get("/deposit/" + id + "/details"))).andExpect(status().is3xxRedirection());
        assertThat(page(get("/deposit"), 200).select("table td a").text()).isEqualTo("Quantum dots in soil");
    }

    private MockHttpServletRequestBuilder authorsForm(UUID id, String action, List<org.shareok.deposit.domain.PublicationRecord.Contributor> cs) {
        MockHttpServletRequestBuilder b = post("/deposit/" + id + "/authors").param("action", action);
        for (var c : cs) {
            b.param("family", c.familyName()).param("given", c.givenName() == null ? "" : c.givenName())
                    .param("orcid", c.orcid() == null ? "" : c.orcid());
        }
        return b;
    }

    // ------------------------------------------------------------------ other paths

    @Autowired org.shareok.deposit.service.DepositService service;

    private UUID depositIn(String n, String state) {
        var d = service.create(new org.shareok.deposit.service.DepositService.DraftInput(
                new org.shareok.deposit.target.TargetId("fake-target"),
                new org.shareok.deposit.domain.PublicationRecord("https://vivo.example.edu/individual/list-" + n,
                        "Paper " + n, List.of(), null, "2026", null, null, null, List.of(), null, null, null), true, false),
                new org.shareok.deposit.service.Actor("it-user", "x@test.invalid", false));
        new org.springframework.jdbc.core.JdbcTemplate(dataSource).update(
                "UPDATE deposit SET state = ? WHERE id = ?", state, d.id());
        return d.id();
    }

    private static List<String> titlesIn(Document d, String headingId) {
        Element section = d.getElementById(headingId).parent();
        return section.select("table td:first-child a").eachText();
    }

    @Test
    void myDepositsIsGroupedAndFinishedOnesCanBeHiddenAndRestored() throws Exception {
        depositIn("draft", "DRAFT");
        UUID review = depositIn("review", "SUBMITTED");
        UUID withdrawn = depositIn("withdrawn", "WITHDRAWN");
        UUID published = depositIn("published", "ARCHIVED");

        Document list = page(get("/deposit"), 200);
        assertThat(titlesIn(list, "attention-heading")).containsExactly("Paper draft");
        assertThat(titlesIn(list, "staff-heading")).containsExactly("Paper review");
        assertThat(titlesIn(list, "finished-heading")).containsExactlyInAnyOrder("Paper withdrawn", "Paper published");
        assertThat(list.select("details summary").text()).isEqualTo("Show 2 finished deposits");
        assertThat(list.getElementById("staff-heading").parent().select("button")).as("no Remove while in review").isEmpty();
        assertThat(list.select("main button").eachText()).containsExactlyInAnyOrder(
                "Remove from list: Paper withdrawn", "Remove from list: Paper published");
        assertThat(list.select("a[href=/deposit/hidden]")).isEmpty();

        String to = redirect(post("/deposit/" + withdrawn + "/hide"));
        assertThat(to).isEqualTo("/deposit");
        Document after = follow(to);
        assertThat(after.select("[role=status]").text())
                .isEqualTo("\u201CPaper withdrawn\u201D was removed from your list. You can bring it back from Hidden deposits.");
        assertThat(titlesIn(after, "finished-heading")).containsExactly("Paper published");
        assertThat(after.select("a[href=/deposit/hidden]").text()).isEqualTo("Hidden deposits (1)");
        assertThat(repo.get(withdrawn).hidden()).isTrue();
        assertThat(repo.get(withdrawn).state().name()).as("hiding changes nothing else").isEqualTo("WITHDRAWN");

        Document hidden = page(get("/deposit/hidden"), 200);
        assertThat(hidden.select("table td:first-child a").eachText()).containsExactly("Paper withdrawn");
        assertThat(hidden.select("main button").text()).isEqualTo("Restore to list: Paper withdrawn");
        redirect(post("/deposit/" + withdrawn + "/restore"));
        assertThat(follow("/deposit").select("[role=status]").text()).isEqualTo("\u201CPaper withdrawn\u201D is back on your list.");
        assertThat(repo.get(withdrawn).hidden()).isFalse();
        assertThat(repo.eventSummaries(withdrawn)).contains("hide from list: - -> - ok", "restore to list: - -> - ok");

        // A hand-made request cannot hide a deposit that is still with library staff.
        Document refused = page(post("/deposit/" + review + "/hide").with(csrf()), 200);
        assertThat(refused.select("h1").text()).isEqualTo("This deposit stays on your list");
        assertThat(repo.get(review).hidden()).isFalse();

        // Hidden is not deleted: a hidden published deposit still blocks depositing the work again.
        redirect(post("/deposit/" + published + "/hide"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> depositIn("published", "DRAFT"))
                .isInstanceOf(org.shareok.deposit.service.DuplicateDepositException.class);
        assertThat(page(get("/deposit/hidden"), 200).select("h1").text()).isEqualTo("Hidden deposits");
    }

    @Test
    void collectionChoiceAndMetadataOnly() throws Exception {
        java.net.URI one = java.net.URI.create("http://fake.invalid/col/1");
        java.net.URI two = java.net.URI.create("http://fake.invalid/col/2");
        FakeTargetAccess.depositorCollections(fake, "vivo-depositor@test.invalid", List.of(one, two));
        UUID id = start("n101");
        Document details = page(get("/deposit/" + id + "/details"), 200);
        assertThat(details.select("input[name=collection]")).hasSize(2);
        assertThat(details.select("input[name=collection][checked]").val()).isEqualTo(one.toString());
        redirect(post("/deposit/" + id + "/details").param("title", "Annual soil report").param("issued", "2019")
                .param("collection", two.toString()));
        assertThat(repo.get(id).collectionIri()).isEqualTo(two);

        Document noFiles = page(post("/deposit/" + id + "/files/continue").with(csrf()), 200);
        assertThat(summaryLinks(noFiles)).containsExactly("#file");
        assertThat(noFiles.select("#metadataOnly")).hasSize(1);
        assertThat(redirect(post("/deposit/" + id + "/files/continue").param("metadataOnly", "true")))
                .isEqualTo("/deposit/" + id + "/rights");
        assertThat(repo.get(id).metadataOnly()).isTrue();
        assertThat(follow("/deposit/" + id + "/review").text()).contains("Collection 2").contains("None: the details only will be sent.");
    }

    @Test
    void filesAndReviewSayWhenUploadsWereDeletedForInactivity() throws Exception {
        UUID id = start("n101");
        Document files = page(get("/deposit/" + id + "/files"), 200);
        assertThat(files.select(".hint").text()).contains("kept for 7 days after you last work on this deposit");
        assertThat(files.select(".notice")).isEmpty();

        redirect(multipart("/deposit/" + id + "/files")
                .file(new MockMultipartFile("file", "old.pdf", "application/pdf", "%PDF-1.4 old".getBytes())));
        org.springframework.jdbc.core.JdbcTemplate jdbc = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        jdbc.update("UPDATE deposit SET updated_at = now() - interval '8 days' WHERE id = ?", id);
        jdbc.update("UPDATE deposit_file SET created_at = now() - interval '8 days' WHERE deposit_id = ?", id);
        service.sweepStaging(20);

        files = page(get("/deposit/" + id + "/files"), 200);
        assertThat(files.select(".notice").text()).contains("were deleted because this deposit was not changed for 7 days");
        assertThat(files.text()).contains("You have not uploaded any files yet.");
        structure(files);
        Document review = page(get("/deposit/" + id + "/review"), 200);
        assertThat(review.select(".notice a").eachAttr("href")).contains("/deposit/" + id + "/files");
        assertThat(review.text()).contains("Upload your files again");
    }

    @Test
    void someoneWhoIsNotAnAuthorIsToldWhyBeforeStarting() throws Exception {
        MvcResult r = mvc.perform(get("/deposit/start").param("publication", NS + "n100").with(user("mallory")))
                .andExpect(status().isForbidden()).andReturn();
        Document d = Jsoup.parse(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        structure(d);
        assertThat(d.select("h1").text()).isEqualTo("Only the publication's authors can deposit it");
        assertThat(d.text()).contains("VIVO does not list you").contains("ORCID iD to be added to your VIVO profile");
        mvc.perform(post("/deposit/start").param("publication", NS + "n100").with(user("mallory")).with(csrf()))
                .andExpect(status().isForbidden());
        assertThat(page(get("/deposit/start").param("publication", NS + "n100"), 200).select("h1").text())
                .as("the dev user is n100's first author").isEqualTo("Deposit this publication to SHAREOK");
    }

    @Test
    void draftsFromARawRecordAreForStaffOnly() throws Exception {
        String body = """
                {"targetId": "fake-target", "rightsAttested": true, "record": {
                  "sourceUri": "https://vivo.example.edu/individual/raw1", "title": "Not from VIVO"}}""";
        mvc.perform(post("/api/deposits").with(user("mallory")).with(csrf())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        mvc.perform(as(post("/api/deposits")).with(csrf())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()); // it-user's account is library staff in the it profile
    }

    @Test
    void startPageSaysWhenTheFallbackAccountWillBeUsed() throws Exception {
        FakeTargetAccess.unknownDepositor(fake, "vivo-depositor@test.invalid");
        Document startPage = page(get("/deposit/start").param("publication", NS + "n100"), 200);
        assertThat(startPage.select(".notice").text()).contains("through the library's account for VIVO deposits");
    }

    @Test
    void reviewListsWhatIsMissingWithLinksToTheSteps() throws Exception {
        UUID id = start("n101");
        Document review = page(get("/deposit/" + id + "/review"), 200);
        assertThat(review.title()).as("not an error state until submit").startsWith("Step 5 of 5");
        assertThat(review.select(".notice a").eachAttr("href")).contains("/deposit/" + id + "/authors",
                "/deposit/" + id + "/files", "/deposit/" + id + "/rights");
        Document afterSubmit = page(post("/deposit/" + id + "/submit").with(csrf()), 200);
        assertThat(afterSubmit.title()).startsWith("Error: Step 5 of 5");
        assertThat(afterSubmit.select(".error-summary a")).isNotEmpty();
        assertThat(fake.callsView()).doesNotContain("CREATE");
    }

    @Test
    void startingTwiceResumesTheSameDraft() throws Exception {
        UUID id = start("n100");
        Document again = page(get("/deposit/start").param("publication", NS + "n100"), 200);
        assertThat(again.select("h1").text()).isEqualTo("You have already started this deposit");
        assertThat(start("n100")).isEqualTo(id);
    }

    @Test
    void withdrawAsksFirstThenWithdraws() throws Exception {
        UUID id = start("n100");
        Document confirm = page(get("/deposit/" + id + "/withdraw"), 200);
        assertThat(confirm.select("h1").text()).isEqualTo("Withdraw this deposit?");
        String to = redirect(post("/deposit/" + id + "/withdraw"));
        assertThat(follow(to).select("[role=status]").text()).contains("withdrawn");
        assertThat(repo.get(id).state().name()).isEqualTo("WITHDRAWN");
    }

    /** A deposit that failed while sending: it has an item in the repository, which withdrawing must delete. */
    private UUID failedWithAnItemInTheRepository(String n) {
        UUID id = depositIn(n, "FAILED_PERMANENT");
        new org.springframework.jdbc.core.JdbcTemplate(dataSource).update("""
                UPDATE deposit SET edit_iri = 'http://fake.invalid/edit/1', edit_media_iri = 'http://fake.invalid/em/1',
                       statement_iri = 'http://fake.invalid/st/1.rdf' WHERE id = ?""", id);
        return id;
    }

    @Test
    void withdrawingWhileTheRepositoryIsDownSaysSoAndChangesNothing() throws Exception {
        UUID id = failedWithAnItemInTheRepository("down");
        FakeTargetAccess.failNext(fake, org.shareok.deposit.service.FakeDepositTarget.Op.WITHDRAW,
                org.shareok.deposit.target.ErrorClass.RETRYABLE);
        String to = redirect(post("/deposit/" + id + "/withdraw"));
        assertThat(to).isEqualTo("/deposit/" + id);
        assertThat(follow(to).select("[role=status]").text())
                .isEqualTo("Your deposit was not withdrawn: SHAREOK could not be reached just now. Nothing has "
                        + "changed. Please try again in a few minutes.");
        assertThat(repo.get(id).state().name()).isEqualTo("FAILED_PERMANENT");

        // and once it answers again, the same button works
        redirect(post("/deposit/" + id + "/withdraw"));
        assertThat(repo.get(id).state().name()).isEqualTo("WITHDRAWN");
    }

    @Test
    void withdrawingWhileDepositsArePausedSaysSoAndChangesNothing() throws Exception {
        UUID id = failedWithAnItemInTheRepository("paused");
        repo.pauseTarget(new org.shareok.deposit.target.TargetId("fake-target"), "test", "test");
        String to = redirect(post("/deposit/" + id + "/withdraw"));
        assertThat(follow(to).select("[role=status]").text()).startsWith("Your deposit was not withdrawn");
        assertThat(repo.get(id).state().name()).isEqualTo("FAILED_PERMANENT");
        assertThat(fake.callsView()).doesNotContain("WITHDRAW");
    }

    @Test
    void problemsGetPlainLanguagePages() throws Exception {
        assertThat(page(get("/deposit/start").param("publication", NS + "p1"), 404).select("h1").text())
                .isEqualTo("Publication not found in VIVO");
        assertThat(page(get("/deposit/start").param("publication", "https://evil.example/x"), 400).select("h1").text())
                .isEqualTo("This link does not point to a VIVO publication");
        UUID id = start("n100");
        MvcResult other = mvc.perform(get("/deposit/" + id + "/details").with(user("someone-else")))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(Jsoup.parse(other.getResponse().getContentAsString()).select("h1").text()).isEqualTo("Deposit not found");
    }

    @Test
    void formsWithoutCsrfAreRefusedAndPagesNeedLogin() throws Exception {
        UUID id = start("n100");
        mvc.perform(as(post("/deposit/" + id + "/details").param("title", "x"))).andExpect(status().isForbidden());
        assertThat(mvc.perform(get("/deposit/start").param("publication", NS + "n100"))
                .andExpect(status().is3xxRedirection()).andReturn().getResponse().getRedirectedUrl())
                .as("a browser is sent to the sign-in page").endsWith("/deposit/login");
        mvc.perform(get("/api/deposits")).andExpect(status().isUnauthorized())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("WWW-Authenticate", org.hamcrest.Matchers.startsWith("Basic")));
        mvc.perform(get("/assets/wizard.css")).andExpect(status().isOk());
        mvc.perform(get("/deposit/help")).andExpect(status().isOk());
    }

    // ------------------------------------------------------------------ sign-in

    private Document anonymous(String path) throws Exception {
        MvcResult r = mvc.perform(get(path).session(session)).andExpect(status().isOk()).andReturn();
        Document d = Jsoup.parse(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        structure(d);
        return d;
    }

    private String signIn(String email, String password) throws Exception {
        return mvc.perform(post("/deposit/login").param("email", email).param("password", password)
                        .session(session).with(csrf()))
                .andExpect(status().is3xxRedirection()).andReturn().getResponse().getRedirectedUrl();
    }

    @Test
    void signInPageWorksWithoutJavaScriptAndPasswordManagers() throws Exception {
        Document login = anonymous("/deposit/login");
        assertThat(login.title()).isEqualTo("Sign in – Deposit to SHAREOK");
        assertThat(login.select("#email").attr("autocomplete")).isEqualTo("username");
        assertThat(login.select("#password").attr("autocomplete")).isEqualTo("current-password");
        assertThat(login.select("body").attr("data-session-timeout-seconds")).as("no session to keep yet").isEmpty();
        assertThat(login.select(".site-header__account")).isEmpty();
        assertThat(login.select("a[href=/deposit/help]")).isNotEmpty();
    }

    @Test
    void wrongPasswordOrEmptyFieldsShowAnErrorSummaryAndKeepTheEmail() throws Exception {
        assertThat(signIn("it-user", "wrong")).endsWith("/deposit/login");
        Document bad = anonymous("/deposit/login");
        assertThat(bad.title()).startsWith("Error: Sign in");
        assertThat(summaryLinks(bad)).containsExactly("#email");
        assertThat(bad.select("#email").attr("aria-invalid")).isEqualTo("true");
        assertThat(bad.select("#email").val()).isEqualTo("it-user");
        assertThat(bad.select("#password").val()).as("never echoed").isEmpty();
        assertThat(anonymous("/deposit/login").title()).as("shown once").startsWith("Sign in");

        signIn("it-user", "");
        Document empty = anonymous("/deposit/login");
        assertThat(summaryLinks(empty)).containsExactly("#password");
        assertThat(empty.select(".error-summary").text()).contains("Enter your password");
    }

    @Test
    void signInReturnsToThePageAskedForAndSignOutEndsTheSession() throws Exception {
        // a real query string, as the VIVO button sends it (.param() would not set one)
        String to = mvc.perform(get("/deposit/start?publication=" + java.net.URLEncoder.encode(NS + "n100",
                        StandardCharsets.UTF_8)).session(session))
                .andReturn().getResponse().getRedirectedUrl();
        assertThat(to).endsWith("/deposit/login");
        assertThat(signIn("it-user", "it-pass")).as("back where the VIVO button pointed")
                .contains("/deposit/start?publication=");

        MvcResult list = mvc.perform(get("/deposit").session(session)).andExpect(status().isOk()).andReturn();
        Document d = Jsoup.parse(list.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(d.select(".site-header__account").text()).contains("Signed in as").contains("Sign out");
        assertThat(d.select(".site-header__account button").attr("type")).isEqualTo("submit");

        assertThat(mvc.perform(post("/deposit/logout").session(session).with(csrf()))
                .andReturn().getResponse().getRedirectedUrl()).endsWith("/deposit/login?signedOut");
        assertThat(mvc.perform(get("/deposit").session(session)).andReturn().getResponse().getRedirectedUrl())
                .endsWith("/deposit/login");
        assertThat(anonymous("/deposit/login?signedOut").select("[role=status]").text()).isEqualTo("You have signed out.");
    }
}
