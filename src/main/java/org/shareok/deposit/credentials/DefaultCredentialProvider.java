package org.shareok.deposit.credentials;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Resolves {@code credentialRef} values:
 * <ul>
 *   <li>{@code env:<PREFIX>}: the environment variables {@code <PREFIX>_USERNAME} and
 *       {@code <PREFIX>_PASSWORD}, e.g. {@code env:SHAREOK_SWORD}. For any secret injector that sets
 *       variables: systemd {@code EnvironmentFile}/credentials, Docker or Kubernetes secrets, a Vault
 *       agent. Read on every call.</li>
 *   <li>{@code file:<path>}: a {@code KEY=value} file with {@code USERNAME} and {@code PASSWORD}
 *       ({@code SWORD_USER}/{@code SWORD_PASSWORD} also accepted), for local development only.
 *       {@code ~} expands to the home directory. The file must not be readable by group or others.
 *       Read on every call, so an edit takes effect at once.</li>
 * </ul>
 * Anything else fails clearly rather than falling back to another source.
 */
@Component
public class DefaultCredentialProvider implements CredentialProvider {

    private final Function<String, String> env;

    @Autowired
    public DefaultCredentialProvider() {
        this(System::getenv);
    }

    DefaultCredentialProvider(Function<String, String> env) {
        this.env = env;
    }

    @Override
    public Credentials resolve(String ref) {
        if (ref == null || ref.isBlank()) {
            throw new CredentialException("target has no credentialRef");
        }
        if (ref.startsWith("file:")) {
            return fromFile(expand(ref.substring("file:".length())));
        }
        if (ref.startsWith("env:")) {
            return fromEnv(ref.substring("env:".length()));
        }
        throw new CredentialException("unsupported credentialRef scheme");
    }

    private Credentials fromEnv(String prefix) {
        if (!prefix.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new CredentialException("env: reference needs a variable prefix like env:SHAREOK_SWORD");
        }
        String user = env.apply(prefix + "_USERNAME");
        String password = env.apply(prefix + "_PASSWORD");
        if (user == null || user.isBlank() || password == null || password.isEmpty()) {
            // names only, never values
            throw new CredentialException("environment variables " + prefix + "_USERNAME and " + prefix
                    + "_PASSWORD are not both set");
        }
        return new Credentials(user, password);
    }

    private static Path expand(String p) {
        if (p.startsWith("~/")) {
            return Path.of(System.getProperty("user.home"), p.substring(2));
        }
        return Path.of(p);
    }

    private static Credentials fromFile(Path path) {
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(path);
            if (perms.contains(PosixFilePermission.GROUP_READ) || perms.contains(PosixFilePermission.OTHERS_READ)) {
                throw new CredentialException("credential file " + path + " is readable by other users (chmod 600)");
            }
            Map<String, String> vals = new HashMap<>();
            for (String line : Files.readAllLines(path)) {
                int eq = line.indexOf('=');
                if (eq > 0 && !line.startsWith("#")) {
                    vals.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
                }
            }
            String user = vals.getOrDefault("USERNAME", vals.get("SWORD_USER"));
            String password = vals.getOrDefault("PASSWORD", vals.get("SWORD_PASSWORD"));
            if (user == null || password == null) {
                throw new CredentialException("credential file " + path + " lacks USERNAME/PASSWORD");
            }
            return new Credentials(user, password);
        } catch (IOException e) {
            throw new CredentialException("cannot read credential file " + path + ": " + e.getClass().getSimpleName());
        }
    }
}
