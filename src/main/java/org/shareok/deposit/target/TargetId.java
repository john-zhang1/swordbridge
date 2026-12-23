package org.shareok.deposit.target;

import java.util.Objects;
import java.util.regex.Pattern;

/** Identifier of a deposit target profile, for example {@code shareok-local}. */
public record TargetId(String value) {

    private static final Pattern VALID = Pattern.compile("[a-z0-9][a-z0-9-]{1,62}");

    public TargetId {
        Objects.requireNonNull(value, "target id");
        if (!VALID.matcher(value).matches()) {
            throw new IllegalArgumentException("invalid target id: " + value);
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
