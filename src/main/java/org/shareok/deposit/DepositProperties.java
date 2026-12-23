package org.shareok.deposit;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code deposit.*} settings.
 *
 * @param stagingDir     where uploaded files wait until the deposit is SUBMITTED (mode 700)
 * @param retryBackoff   delay before each retry (plan: 1 min, 5 min, 30 min, 2 h), last one repeats
 * @param maxAttempts    total tries of a step before FAILED_PERMANENT (plan: 6)
 * @param statusPollInterval how often a SUBMITTED deposit is checked for archiving or rejection
 * @param stagingRetention how long an editable draft may sit without activity before its staged
 *                       files are deleted (7 days). The draft itself is kept.
 * @param fallbackRepositoryLogin the pre-created designated repository account (DSpace: EPerson email)
 *                       used On-Behalf-Of researchers who have no account or no collection there
 */
@ConfigurationProperties("deposit")
public record DepositProperties(
        Path stagingDir,
        List<Duration> retryBackoff,
        int maxAttempts,
        Duration statusPollInterval,
        Worker worker,
        DevUser devUser,
        String fallbackRepositoryLogin,
        Duration stagingRetention) {

    public DepositProperties {
        stagingDir = stagingDir == null ? Path.of("var/staging") : stagingDir;
        retryBackoff = retryBackoff == null || retryBackoff.isEmpty()
                ? List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(30), Duration.ofHours(2))
                : List.copyOf(retryBackoff);
        maxAttempts = maxAttempts <= 0 ? 6 : maxAttempts;
        statusPollInterval = statusPollInterval == null ? Duration.ofMinutes(15) : statusPollInterval;
        worker = worker == null ? new Worker(false, Duration.ofMinutes(1), Duration.ofMinutes(10), null) : worker;
        stagingRetention = stagingRetention == null ? Duration.ofDays(7) : stagingRetention;
    }

    /**
     * The background job worker: retries due deposits and polls SUBMITTED ones every {@code interval};
     * sweeps the staging area every {@code sweepInterval}.
     */
    public record Worker(boolean enabled, Duration interval, Duration lease, Duration sweepInterval) {
        public Worker {
            interval = interval == null ? Duration.ofMinutes(1) : interval;
            lease = lease == null ? Duration.ofMinutes(10) : lease;
            sweepInterval = sweepInterval == null ? Duration.ofHours(1) : sweepInterval;
        }
    }

    /**
     * Development and test login. {@code repositoryLogin} is what
     * gets sent as On-Behalf-Of (the DSpace EPerson email).
     */
    public record DevUser(String username, String password, String repositoryLogin, String displayName,
                          String orcid) {
    }
}
