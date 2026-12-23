package org.shareok.deposit.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Errors for one page, in the order the fields appear, so the error summary (plan 8.3, SC 3.3.1)
 * lists them in page order and each entry links to its field ({@code #fieldId}).
 */
public final class FormErrors {

    /** One summary entry: message and the page anchor it links to. */
    public record Entry(String fieldId, String message, String href) {
    }

    private final Map<String, Entry> byField = new LinkedHashMap<>();

    public FormErrors add(String fieldId, String message) {
        byField.putIfAbsent(fieldId, new Entry(fieldId, message, "#" + fieldId));
        return this;
    }

    /** An entry that links to another page (the review page links to the step to fix). */
    public FormErrors addLink(String key, String message, String href) {
        byField.putIfAbsent(key, new Entry(key, message, href));
        return this;
    }

    public boolean any() {
        return !byField.isEmpty();
    }

    public boolean has(String fieldId) {
        return byField.containsKey(fieldId);
    }

    public String message(String fieldId) {
        Entry e = byField.get(fieldId);
        return e == null ? null : e.message();
    }

    public List<Entry> entries() {
        return new ArrayList<>(byField.values());
    }
}
