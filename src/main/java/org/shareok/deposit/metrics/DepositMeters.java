package org.shareok.deposit.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import org.shareok.deposit.domain.DepositState;
import org.shareok.deposit.target.TargetId;
import org.springframework.stereotype.Component;

/**
 * The service's counters and timers (plan 11, "Metrics"). Gauges read from the database are in
 * {@link DepositGauges}. Every tag has a small, fixed set of values: target ids, state names, error
 * classes, operation names. Never a deposit id, title, person or URL.
 *
 * <p>Prometheus names (with {@code micrometer-registry-prometheus}) are the dotted names with
 * underscores, plus {@code _total} for counters and {@code _seconds_*} for timers.
 */
@Component
public class DepositMeters {

    /** Buckets for time-in-state: minutes for sending, days for review. */
    private static final Duration[] STATE_SLOS = {Duration.ofMinutes(1), Duration.ofMinutes(10), Duration.ofHours(1),
            Duration.ofHours(6), Duration.ofDays(1), Duration.ofDays(3), Duration.ofDays(7), Duration.ofDays(30)};

    private final MeterRegistry registry;

    public DepositMeters(MeterRegistry registry) {
        this.registry = registry;
    }

    public MeterRegistry registry() {
        return registry;
    }

    /** A deposit left {@code from} for {@code to} after being in it since {@code enteredAt}. */
    public void leftState(TargetId target, DepositState from, DepositState to, Instant enteredAt, Instant now) {
        if (enteredAt == null) {
            return;
        }
        Timer.builder("deposit.state.duration").description("Time a deposit spent in a state before leaving it")
                .tag("target", target.value()).tag("state", from.name()).tag("to", to.name())
                .serviceLevelObjectives(STATE_SLOS).register(registry)
                .record(Duration.between(enteredAt, now).isNegative() ? Duration.ZERO : Duration.between(enteredAt, now));
    }

    /** A send step failed; {@code permanent} if the deposit is now FAILED_PERMANENT. */
    public void failure(TargetId target, String errorClass, boolean permanent) {
        Counter.builder("deposit.failures").description("Failed send steps, by error class")
                .tag("target", target.value()).tag("error_class", errorClass)
                .tag("outcome", permanent ? "permanent" : "retryable").register(registry).increment();
    }

    /** A failed deposit was resumed, by the worker or by staff. */
    public void retry(TargetId target, boolean byWorker) {
        Counter.builder("deposit.retries").description("Failed deposits resumed")
                .tag("target", target.value()).tag("by", byWorker ? "worker" : "staff").register(registry).increment();
    }

    /** A repository was paused: automatically (it refused credentials/configuration) or by staff. */
    public void paused(TargetId target, boolean byStaff) {
        Counter.builder("deposit.target.pauses").description("Repository connections paused")
                .tag("target", target.value()).tag("cause", byStaff ? "staff" : "refused").register(registry)
                .increment();
    }

    /**
     * One HTTP call to a repository. {@code status} is the HTTP status, or {@code timeout},
     * {@code io_error} or {@code credential_error} when there was none.
     */
    public void targetRequest(TargetId target, String operation, String status, long nanos) {
        Timer.builder("deposit.target.requests").description("Calls to a repository (SWORD), by operation and status")
                .tag("target", target.value()).tag("operation", operation).tag("status", status)
                .publishPercentileHistogram(false)
                .serviceLevelObjectives(Duration.ofMillis(250), Duration.ofSeconds(1), Duration.ofSeconds(5),
                        Duration.ofSeconds(30), Duration.ofMinutes(2))
                .register(registry).record(Duration.ofNanos(nanos));
    }

    /** The VIVO write-back: linked, already_linked, skipped, failed, refused (credential/permission). */
    public void vivoLink(String outcome) {
        Counter.builder("deposit.vivo.links").description("Repository links written back to VIVO")
                .tag("outcome", outcome).register(registry).increment();
    }

    /** A sign-in: success, failure (bad password, no account) or throttled. */
    public void login(String outcome) {
        Counter.builder("deposit.logins").description("Sign-ins to SwordBridge")
                .tag("outcome", outcome).register(registry).increment();
    }
}
