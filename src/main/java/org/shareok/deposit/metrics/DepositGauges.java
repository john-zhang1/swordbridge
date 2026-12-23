package org.shareok.deposit.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.shareok.deposit.domain.DepositState;
import org.shareok.deposit.target.DepositTarget;
import org.shareok.deposit.target.TargetRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Gauges read from the database (plan 11: deposits by state and target, queue depth), refreshed
 * every {@code deposit.metrics.refresh} (30s) rather than on each scrape, so scrapes never load the
 * database. Every known target gets every state, zeros included, so alert expressions never meet a
 * missing series. {@code deposit.gauges.refreshed} says when they were last read: a stale value
 * means the refresh is failing (alert "DepositMetricsStale").
 */
@Component
public class DepositGauges {

    private static final Logger log = LoggerFactory.getLogger(DepositGauges.class);

    /** States a deposit waits in, whose oldest member's age is published. */
    static final Set<DepositState> AGED = java.util.EnumSet.of(DepositState.VALIDATED, DepositState.ENTRY_CREATED,
            DepositState.FILES_SENT, DepositState.SUBMITTED, DepositState.ARCHIVED, DepositState.FAILED_RETRYABLE,
            DepositState.FAILED_PERMANENT);

    private final JdbcClient jdbc;
    private final TargetRegistry targets;
    private final Clock clock;

    private final MultiGauge deposits;
    private final MultiGauge oldest;
    private final MultiGauge retriesDue;
    private final MultiGauge paused;
    private final AtomicLong refreshed = new AtomicLong();

    public DepositGauges(JdbcClient jdbc, TargetRegistry targets, Clock clock, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.targets = targets;
        this.clock = clock;
        deposits = MultiGauge.builder("deposit.deposits").description("Deposits by target and state")
                .register(registry);
        oldest = MultiGauge.builder("deposit.state.oldest.age").baseUnit("seconds")
                .description("How long the longest-waiting deposit has been in this state (0: none)")
                .register(registry);
        retriesDue = MultiGauge.builder("deposit.retries.due")
                .description("Failed deposits due for a retry now (queue depth); not sent while paused")
                .register(registry);
        paused = MultiGauge.builder("deposit.target.paused").description("1 while deposits to the target are paused")
                .register(registry);
        Gauge.builder("deposit.gauges.refreshed", refreshed, AtomicLong::get).baseUnit("seconds")
                .description("Unix time the database gauges were last read").register(registry);
    }

    @Scheduled(fixedDelayString = "${deposit.metrics.refresh:PT30S}", initialDelay = 0)
    public void refresh() {
        try {
            read();
        } catch (RuntimeException e) {
            // keep the last values; deposit.gauges.refreshed going stale is the signal
            log.warn("metrics refresh failed: {}", e.toString());
        }
    }

    void read() {
        Instant now = clock.instant();
        record Row(String target, String state, long count, Instant oldest, long due) {
        }
        List<Row> rows = jdbc.sql("""
                SELECT target_id, state, count(*) AS n, min(state_entered_at) AS oldest,
                       count(*) FILTER (WHERE state = 'FAILED_RETRYABLE' AND next_attempt_at <= now()) AS due
                FROM deposit GROUP BY target_id, state""")
                .query((rs, i) -> new Row(rs.getString("target_id"), rs.getString("state"), rs.getLong("n"),
                        toInstant(rs.getTimestamp("oldest")), rs.getLong("due"))).list();
        Set<String> pausedTargets = new java.util.HashSet<>(
                jdbc.sql("SELECT target_id FROM target_pause").query(String.class).list());

        Map<String, Row> byKey = new HashMap<>();
        rows.forEach(r -> byKey.put(r.target() + "|" + r.state(), r));
        List<String> ids = new ArrayList<>(targets.all().stream().map(DepositTarget::id).map(t -> t.value()).toList());
        rows.stream().map(Row::target).distinct().filter(t -> !ids.contains(t)).forEach(ids::add); // removed targets

        List<MultiGauge.Row<?>> count = new ArrayList<>();
        List<MultiGauge.Row<?>> age = new ArrayList<>();
        List<MultiGauge.Row<?>> due = new ArrayList<>();
        List<MultiGauge.Row<?>> pause = new ArrayList<>();
        for (String t : ids) {
            long dueNow = 0;
            for (DepositState s : DepositState.values()) {
                Row r = byKey.get(t + "|" + s.name());
                count.add(MultiGauge.Row.of(Tags.of("target", t, "state", s.name()), r == null ? 0 : r.count()));
                if (AGED.contains(s)) {
                    long secs = r == null || r.oldest() == null ? 0
                            : Math.max(0, java.time.Duration.between(r.oldest(), now).toSeconds());
                    age.add(MultiGauge.Row.of(Tags.of("target", t, "state", s.name()), secs));
                }
                dueNow += r == null ? 0 : r.due();
            }
            due.add(MultiGauge.Row.of(Tags.of("target", t), dueNow));
            pause.add(MultiGauge.Row.of(Tags.of("target", t), pausedTargets.contains(t) ? 1 : 0));
        }
        deposits.register(count, true);
        oldest.register(age, true);
        retriesDue.register(due, true);
        paused.register(pause, true);

        refreshed.set(now.getEpochSecond());
    }

    private static Instant toInstant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
