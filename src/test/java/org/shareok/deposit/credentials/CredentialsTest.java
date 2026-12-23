package org.shareok.deposit.credentials;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CredentialsTest {

    @Test
    void toStringNeverShowsThePassword() {
        Credentials c = new Credentials("svc@x", "hunter2-very-secret");
        assertThat(c.toString()).doesNotContain("hunter2").contains("svc@x");
        assertThat(c.basicAuthorization()).startsWith("Basic ");
    }

    @Test
    void readsAPrivateFile(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("t.env");
        Files.writeString(f, "# comment\nSWORD_USER=svc@x\nSWORD_PASSWORD=abc=def\n");
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
        Credentials c = new DefaultCredentialProvider().resolve("file:" + f);
        assertThat(c.username()).isEqualTo("svc@x");
        assertThat(c.basicAuthorization()).isEqualTo(new Credentials("svc@x", "abc=def").basicAuthorization());
    }

    @Test
    void refusesAWorldReadableFile(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("t.env");
        Files.writeString(f, "SWORD_USER=a\nSWORD_PASSWORD=b\n");
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r--r--"));
        assertThatThrownBy(() -> new DefaultCredentialProvider().resolve("file:" + f))
                .isInstanceOf(CredentialException.class).hasMessageContaining("chmod 600");
    }

    @Test
    void unknownSchemesFailClearly() {
        assertThatThrownBy(() -> new DefaultCredentialProvider().resolve("arn:aws:secretsmanager:us-east-1:1:secret:x"))
                .isInstanceOf(CredentialException.class).hasMessageContaining("unsupported");
        assertThatThrownBy(() -> new DefaultCredentialProvider().resolve("vault:x"))
                .isInstanceOf(CredentialException.class);
    }

    @Test
    void readsUsernameAndPasswordFromEnvironmentVariables() {
        java.util.Map<String, String> env = java.util.Map.of("SHAREOK_SWORD_USERNAME", "svc@x",
                "SHAREOK_SWORD_PASSWORD", "env-secret-value");
        DefaultCredentialProvider p = new DefaultCredentialProvider(env::get);
        assertThat(p.resolve("env:SHAREOK_SWORD").username()).isEqualTo("svc@x");
        assertThat(p.resolve("env:SHAREOK_SWORD").password()).isEqualTo("env-secret-value");
        assertThatThrownBy(() -> p.resolve("env:OTHER")).isInstanceOf(CredentialException.class)
                .hasMessageContaining("OTHER_USERNAME").hasMessageNotContaining("env-secret-value");
        assertThatThrownBy(() -> p.resolve("env:bad-name")).isInstanceOf(CredentialException.class);
    }
}
