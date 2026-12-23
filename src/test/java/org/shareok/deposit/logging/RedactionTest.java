package org.shareok.deposit.logging;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.spi.LoggingEvent;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RedactionTest {

    private static final String SECRET = "Zx9-very-SECRET-value";

    @ParameterizedTest
    @ValueSource(strings = {
            "Authorization: Basic " + SECRET,
            "authorization=Bearer " + SECRET,
            "header Proxy-Authorization: " + SECRET,
            "Cookie: JSESSIONID=" + SECRET + "; other=1",
            "password=" + SECRET,
            "{\"password\":\"" + SECRET + "\"}",
            "SWORD_PASSWORD=" + SECRET,
            "client_secret: " + SECRET,
            "api-key=" + SECRET,
            "connect to https://user:" + SECRET + "@host/x",
            "sent Basic " + SECRET + " upstream"})
    void masksCredentials(String line) {
        assertThat(Redactor.redact(line)).doesNotContain(SECRET).contains(Redactor.MASK);
    }

    @Test
    void leavesOrdinaryTextAlone() {
        String s = "target=shareok-local op=\"create entry\" POST http://localhost:8080/server/swordv2/collection/1 -> 201";
        assertThat(Redactor.redact(s)).isEqualTo(s);
    }

    @Test
    void theLogPatternRedactsMessagesAndStackTraces() {
        LoggerContext ctx = new LoggerContext();
        PatternLayout layout = new PatternLayout();
        layout.setContext(ctx);
        @SuppressWarnings("unchecked")
        Map<String, String> rules = (Map<String, String>) ctx.getObject(ch.qos.logback.core.CoreConstants.PATTERN_RULE_REGISTRY);
        if (rules == null) {
            rules = new java.util.HashMap<>();
            ctx.putObject(ch.qos.logback.core.CoreConstants.PATTERN_RULE_REGISTRY, rules);
        }
        rules.put("redactedMsg", RedactingMessageConverter.class.getName());
        rules.put("redactedEx", RedactingThrowableConverter.class.getName());
        layout.setPattern("%redactedMsg%n%redactedEx");
        layout.start();
        LoggingEvent e = new LoggingEvent("x", ctx.getLogger("t"), Level.WARN, "login with password={}",
                new IllegalStateException("upstream said Authorization: Basic " + SECRET), new Object[]{SECRET});
        String out = layout.doLayout(e);
        assertThat(out).doesNotContain(SECRET).contains("IllegalStateException");
    }
}
