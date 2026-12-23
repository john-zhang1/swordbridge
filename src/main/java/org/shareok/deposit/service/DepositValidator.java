package org.shareok.deposit.service;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.shareok.deposit.crosswalk.YamlCrosswalk;
import org.shareok.deposit.domain.PublicationRecord;

/** Checks run before anything is sent ("Validation before deposit"). */
public final class DepositValidator {

    private static final Pattern DATE = Pattern.compile("\\d{4}(-(0[1-9]|1[0-2])(-(0[1-9]|[12]\\d|3[01]))?)?");

    /** A problem the wizard shows next to {@code field}. */
    public record Problem(String field, String message) {
    }

    private DepositValidator() {
    }

    public static List<Problem> validate(Deposit d, List<DepositFile> files) {
        return validate(d, files, true);
    }

    /** @param metadataOnlyAllowed the repository accepts deposits without files (its profile's {@code metadataOnly}) */
    public static List<Problem> validate(Deposit d, List<DepositFile> files, boolean metadataOnlyAllowed) {
        List<Problem> p = new ArrayList<>();
        PublicationRecord r = d.record();
        if (blank(r.title())) {
            p.add(new Problem("title", "Enter a title."));
        }
        if (r.contributors().isEmpty()) {
            p.add(new Problem("contributors", "Add at least one author."));
        }
        for (int i = 0; i < r.contributors().size(); i++) {
            if (blank(r.contributors().get(i).familyName())) {
                p.add(new Problem("contributors[" + i + "]", "Enter the author's family name."));
            }
        }
        if (blank(r.issued())) {
            p.add(new Problem("issued", "Enter the date of publication."));
        } else if (!DATE.matcher(r.issued()).matches()) {
            p.add(new Problem("issued", "Enter the date as YYYY, YYYY-MM or YYYY-MM-DD."));
        }
        if (!blank(r.doi()) && YamlCrosswalk.normalizeDoi(r.doi()) == null) {
            p.add(new Problem("doi", "Enter a DOI that starts with 10., for example 10.1234/abcd."));
        }
        if (!isHttpUri(r.sourceUri())) {
            p.add(new Problem("sourceUri", "The publication's source address is missing or invalid."));
        }
        if (!d.rightsAttested()) {
            p.add(new Problem("rightsAttested", "Confirm that you have the right to deposit this work."));
        }
        if (files.isEmpty() && !(d.metadataOnly() && metadataOnlyAllowed)) {
            p.add(new Problem("files", metadataOnlyAllowed
                    ? "Attach at least one file, or choose a metadata-only deposit."
                    : "Attach at least one file."));
        }
        return p;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static boolean isHttpUri(String s) {
        if (blank(s)) {
            return false;
        }
        try {
            URI u = new URI(s);
            return ("http".equals(u.getScheme()) || "https".equals(u.getScheme())) && u.getHost() != null;
        } catch (Exception e) {
            return false;
        }
    }
}
