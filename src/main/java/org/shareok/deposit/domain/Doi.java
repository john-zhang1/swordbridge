package org.shareok.deposit.domain;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * DOI normalisation shared by the crosswalk and the duplicate check, so both agree on what "the same
 * DOI" means. SHAREOK stores DOIs in several forms (in dc.identifier.doi, 2026-11: 1,526 bare
 * {@code 10.…}, 113 {@code https://doi.org/…}, 7 {@code https://dx.doi.org/…}, 8 {@code doi:…}).
 */
public final class Doi {

    private static final Pattern PREFIX = Pattern.compile("(?i)^(doi:\\s*|(https?://)?(dx\\.)?doi\\.org/)");
    private static final Pattern SHAPE = Pattern.compile("10\\.\\d{1,9}(\\.\\d+)*/\\S+");

    private Doi() {
    }

    /** The bare DOI ({@code 10.1234/abc}), or null if the value is not a DOI. Case is preserved. */
    public static String bare(String value) {
        if (value == null) {
            return null;
        }
        String d = PREFIX.matcher(value.strip()).replaceFirst("");
        return SHAPE.matcher(d).matches() ? d : null;
    }

    /** {@code https://doi.org/10.…}, or null if the value is not a DOI. */
    public static String url(String value) {
        String b = bare(value);
        return b == null ? null : "https://doi.org/" + b;
    }

    /** Comparison key: DOIs are case-insensitive (DOI Handbook 2.4). */
    public static String key(String value) {
        String b = bare(value);
        return b == null ? null : b.toLowerCase(Locale.ROOT);
    }
}
