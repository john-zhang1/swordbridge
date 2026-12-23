package org.shareok.deposit.logging;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Masks credentials in log text: Authorization and Cookie header values,
 * Basic/Bearer tokens, and the value of any key named like password, secret, token or api key.
 * This is the last line of defence; code must not log secrets in the first place.
 */
public final class Redactor {

    static final String MASK = "<redacted>";

    private static final List<Pattern> PATTERNS = List.of(
            // Authorization: Basic xxx / Bearer xxx, Proxy-Authorization, Cookie / Set-Cookie headers
            Pattern.compile("(?i)((?:proxy-)?authorization\\s*[:=]\\s*)(?:(basic|bearer|digest)\\s+)?[^\\s,;]+"),
            Pattern.compile("(?i)((?:set-)?cookie\\s*[:=]\\s*)[^\\r\\n]+"),
            // bare scheme + token anywhere (e.g. inside an exception message)
            Pattern.compile("(?i)(\\b(?:basic|bearer)\\s+)[A-Za-z0-9+/=._~-]{8,}"),
            // key=value / key: value / "key":"value" for sensitive key names
            Pattern.compile("(?i)([\"']?[\\w.-]*(?:password|passwd|pwd|secret|token|api[_-]?key|credential)[\\w.-]*[\"']?"
                    + "\\s*[:=]\\s*[\"']?)[^\\s\"',;&}]+"),
            // user:password@ in URLs
            Pattern.compile("(?i)(\\b[a-z][a-z0-9+.-]*://[^/\\s:@]+:)[^@\\s/]+(?=@)"));

    private Redactor() {
    }

    public static String redact(String s) {
        if (s == null || s.isEmpty()) {
            return s;
        }
        String out = s;
        for (Pattern p : PATTERNS) {
            Matcher m = p.matcher(out);
            StringBuilder b = new StringBuilder();
            while (m.find()) {
                String keep = m.group(1) + (m.groupCount() >= 2 && m.group(2) != null ? m.group(2) + " " : "");
                m.appendReplacement(b, Matcher.quoteReplacement(keep + MASK));
            }
            m.appendTail(b);
            out = b.toString();
        }
        return out;
    }
}
