package org.shareok.deposit.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class LoginThrottleTest {

    static final class Tick extends Clock {
        Instant now = Instant.parse("2026-11-12T12:00:00Z");

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId z) {
            return this;
        }
    }

    final Tick clock = new Tick();
    final LoginThrottle t = new LoginThrottle(clock);

    @Test
    void fiveFailuresLockTheAccountForFifteenMinutes() {
        for (int i = 0; i < LoginThrottle.PER_ACCOUNT; i++) {
            assertThat(t.allowed("Jane@OU.edu", "10.0.0.1")).isTrue();
            t.failed("Jane@OU.edu", "10.0.0.1");
        }
        assertThat(t.allowed("jane@ou.edu ", "10.0.0.2")).as("same account, any case, any address").isFalse();
        assertThat(t.allowed("bob@ou.edu", "10.0.0.1")).as("other accounts unaffected").isTrue();
        clock.now = clock.now.plus(LoginThrottle.WINDOW).plusSeconds(1);
        assertThat(t.allowed("jane@ou.edu", "10.0.0.1")).isTrue();
    }

    @Test
    void oneAddressTryingManyAccountsIsStopped() {
        for (int i = 0; i < LoginThrottle.PER_ADDRESS; i++) {
            t.failed("user" + i + "@ou.edu", "203.0.113.9");
        }
        assertThat(t.allowed("new@ou.edu", "203.0.113.9")).isFalse();
        assertThat(t.allowed("new@ou.edu", "203.0.113.10")).isTrue();
    }

    @Test
    void successClearsTheAccountCount() {
        for (int i = 0; i < LoginThrottle.PER_ACCOUNT - 1; i++) {
            t.failed("jane@ou.edu", "10.0.0.1");
        }
        t.succeeded("jane@ou.edu");
        t.failed("jane@ou.edu", "10.0.0.1");
        assertThat(t.allowed("jane@ou.edu", "10.0.0.1")).isTrue();
    }
}
