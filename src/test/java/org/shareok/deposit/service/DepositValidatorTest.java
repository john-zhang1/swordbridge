package org.shareok.deposit.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.shareok.deposit.domain.DepositState;
import org.shareok.deposit.domain.PublicationRecord;
import org.shareok.deposit.domain.PublicationRecord.Contributor;
import org.shareok.deposit.target.TargetId;

class DepositValidatorTest {

    static Deposit deposit(PublicationRecord r, boolean attested, boolean metadataOnly) {
        return new Deposit(UUID.randomUUID(), new TargetId("t1"), r.sourceUri(), r.doi(), "u", "u@x", DepositState.DRAFT,
                null, r, attested, metadataOnly, URI.create("http://x/col"), null, null, 0, null, null, null,
                Instant.now(), Instant.now(), null, null, null, null);
    }

    static PublicationRecord good() {
        return new PublicationRecord("https://vivo.example.edu/individual/n1", "Title",
                List.of(new Contributor("Depositor", "Jane", null)), "10.1/x", "2026-03", null, null, null, null, null,
                "CC BY 4.0", null);
    }

    static DepositFile file() {
        return new DepositFile(UUID.randomUUID(), UUID.randomUUID(), "a.pdf", "application/pdf", 10, "0".repeat(32),
                "k", 0, null);
    }

    private static List<String> fields(List<DepositValidator.Problem> p) {
        return p.stream().map(DepositValidator.Problem::field).toList();
    }

    @Test
    void completeDepositPasses() {
        assertThat(DepositValidator.validate(deposit(good(), true, false), List.of(file())))
                .isEmpty();
    }

    @Test
    void reportsEveryMissingRequirement() {
        PublicationRecord r = new PublicationRecord("ftp://bad", " ", List.of(new Contributor(" ", "J", null)),
                "nope", "15/03/2026", null, null, null, null, null, null, null);
        assertThat(fields(DepositValidator.validate(deposit(r, false, false), List.of())))
                .containsExactlyInAnyOrder("title", "contributors[0]", "issued", "doi", "sourceUri", "rightsAttested",
                        "files");
    }

    @Test
    void metadataOnlyNeedsNoFile() {
        assertThat(DepositValidator.validate(deposit(good(), true, true), List.of())).isEmpty();
    }
}
