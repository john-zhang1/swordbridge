package org.shareok.deposit.files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.shareok.deposit.DepositProperties;

class FileStagingTest {

    @TempDir
    Path root;
    FileStaging staging;
    final UUID deposit = UUID.randomUUID();

    @BeforeEach
    void setUp() throws Exception {
        staging = new FileStaging(new DepositProperties(root, null, 0, null, null, null, null, null));
    }

    private FileStaging.Staged stage(String name, byte[] content, long max) throws Exception {
        return staging.stage(deposit, name, new ByteArrayInputStream(content), max);
    }

    @Test
    void stagesAPdfWithChecksumAndServerChosenType() throws Exception {
        byte[] pdf = "%PDF-1.7 hello".getBytes(StandardCharsets.US_ASCII);
        var s = stage("C:\\Users\\me\\paper.PDF", pdf, 1000);
        assertThat(s.filename()).isEqualTo("paper.PDF");
        assertThat(s.contentType()).isEqualTo("application/pdf");
        assertThat(s.size()).isEqualTo(pdf.length);
        assertThat(s.md5Hex()).hasSize(32);
        assertThat(Files.readAllBytes(staging.path(s.storageKey()))).isEqualTo(pdf);
    }

    @Test
    void rejectsContentThatDoesNotMatchTheExtension() {
        assertThatThrownBy(() -> stage("evil.pdf", "MZ\u0090\u0000".getBytes(StandardCharsets.ISO_8859_1), 1000))
                .isInstanceOf(RejectedFileException.class).hasMessageContaining("does not match");
        assertThatThrownBy(() -> stage("data.csv", new byte[]{'a', 0, 'b'}, 1000))
                .isInstanceOf(RejectedFileException.class);
    }

    @Test
    void rejectsTypesNotOnTheAllowlist() {
        assertThatThrownBy(() -> stage("run.exe", new byte[]{1, 2}, 1000)).isInstanceOf(RejectedFileException.class)
                .hasMessageContaining(".exe");
        assertThatThrownBy(() -> stage("noextension", new byte[]{1}, 1000)).isInstanceOf(RejectedFileException.class);
    }

    @Test
    void rejectsOversizeAndEmptyFilesAndLeavesNothingBehind() throws Exception {
        assertThatThrownBy(() -> stage("big.pdf", "%PDF-1234567890".getBytes(StandardCharsets.US_ASCII), 5))
                .isInstanceOf(RejectedFileException.class).hasMessageContaining("larger");
        assertThatThrownBy(() -> stage("empty.pdf", new byte[0], 5)).isInstanceOf(RejectedFileException.class);
        try (var files = Files.walk(root)) {
            assertThat(files.filter(Files::isRegularFile)).isEmpty();
        }
    }

    @Test
    void sanitisesNames() {
        assertThat(FileStaging.sanitize("../../etc/passwd.csv")).isEqualTo("passwd.csv");
        assertThat(FileStaging.sanitize("..hidden.pdf")).isEqualTo("hidden.pdf");
        assertThat(FileStaging.sanitize("a\u0000b\r\n\"c\".pdf")).isEqualTo("abc.pdf");
        assertThat(FileStaging.sanitize("量子 résumé.pdf")).isEqualTo("量子 résumé.pdf");
        assertThat(FileStaging.sanitize("x".repeat(300) + ".pdf")).hasSize(200).endsWith(".pdf");
    }

    @Test
    void storageKeysCannotEscapeTheRoot() {
        assertThatThrownBy(() -> staging.path("../outside")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deleteAllRemovesTheDepositsFiles() throws Exception {
        var s = stage("a.csv", "x,y\n1,2\n".getBytes(StandardCharsets.UTF_8), 1000);
        staging.deleteAll(deposit);
        assertThat(Files.exists(staging.path(s.storageKey()))).isFalse();
        assertThat(Files.exists(root.resolve(deposit.toString()))).isFalse();
    }
}
