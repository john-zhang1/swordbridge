package org.shareok.deposit.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Limits failed sign-ins, so the service can't be used to guess repository (often campus LDAP)
 * passwords: {@value #PER_ACCOUNT} failures per account or {@value #PER_ADDRESS} per client address
 * within {@link #WINDOW}, after which attempts are refused without asking the repository. In memory:
 * each instance counts its own. The address is the connection's ({@code request.getRemoteAddr()}),
 * never an X-Forwarded-For header a client could forge; behind a proxy, set
 * {@code server.forward-headers-strategy} so it is the real client.
 */
@Component
public class LoginThrottle {

    static final int PER_ACCOUNT = 5;
    static final int PER_ADDRESS = 30;
    static final Duration WINDOW = Duration.ofMinutes(15);

    private final Clock clock;
    private final Map<String, Deque<Instant>> failures = new HashMap<>();

    public LoginThrottle(Clock clock) {
        this.clock = clock;
    }

    /** True if another attempt for this account from this address may go to the repository. */
    public synchronized boolean allowed(String account, String address) {
        Instant now = clock.instant();
        return recent(key("a", account), now) < PER_ACCOUNT && recent(key("ip", address), now) < PER_ADDRESS;
    }

    public synchronized void failed(String account, String address) {
        Instant now = clock.instant();
        failures.computeIfAbsent(key("a", account), k -> new ArrayDeque<>()).addLast(now);
        failures.computeIfAbsent(key("ip", address), k -> new ArrayDeque<>()).addLast(now);
    }

    /** A successful sign-in clears the account's count (not the address's). */
    public synchronized void succeeded(String account) {
        failures.remove(key("a", account));
    }

    private int recent(String key, Instant now) {
        Deque<Instant> d = failures.get(key);
        if (d == null) {
            return 0;
        }
        while (!d.isEmpty() && !d.peekFirst().isAfter(now.minus(WINDOW))) {
            d.removeFirst();
        }
        if (d.isEmpty()) {
            failures.remove(key);
            return 0;
        }
        return d.size();
    }

    private static String key(String kind, String value) {
        return kind + ":" + (value == null ? "?" : value.strip().toLowerCase(Locale.ROOT));
    }
}
