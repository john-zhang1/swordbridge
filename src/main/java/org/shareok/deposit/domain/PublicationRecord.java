package org.shareok.deposit.domain;

import java.util.List;

/**
 * Source-neutral description of a publication. VIVO is the first producer; the
 * crosswalk turns this into a target's metadata. Optional fields are null or empty, never "".
 * Records stored before volume/issue/pages existed load with those fields null.
 */
public record PublicationRecord(
        String sourceUri,
        String title,
        List<Contributor> contributors,
        String doi,
        String issued,
        String abstractText,
        String venue,
        String issn,
        List<String> subjects,
        String type,
        String rights,
        String rightsUri,
        String volume,
        String issue,
        String pageStart,
        String pageEnd) {

    public PublicationRecord {
        contributors = contributors == null ? List.of() : List.copyOf(contributors);
        subjects = subjects == null ? List.of() : List.copyOf(subjects);
    }

    /** Without citation parts (volume, issue, pages). */
    public PublicationRecord(String sourceUri, String title, List<Contributor> contributors, String doi, String issued,
                             String abstractText, String venue, String issn, List<String> subjects, String type,
                             String rights, String rightsUri) {
        this(sourceUri, title, contributors, doi, issued, abstractText, venue, issn, subjects, type, rights, rightsUri,
                null, null, null, null);
    }

    /** The wizard's "Publication details" step; everything else is kept. */
    public PublicationRecord withDetails(String title, String doi, String issued, String abstractText, String venue,
                                         List<String> subjects, String volume, String issue, String pageStart,
                                         String pageEnd) {
        return new PublicationRecord(sourceUri, title, contributors, doi, issued, abstractText, venue, issn, subjects,
                type, rights, rightsUri, volume, issue, pageStart, pageEnd);
    }

    public PublicationRecord withContributors(List<Contributor> newContributors) {
        return new PublicationRecord(sourceUri, title, newContributors, doi, issued, abstractText, venue, issn, subjects,
                type, rights, rightsUri, volume, issue, pageStart, pageEnd);
    }

    public PublicationRecord withRights(String newRights, String newRightsUri) {
        return new PublicationRecord(sourceUri, title, contributors, doi, issued, abstractText, venue, issn, subjects,
                type, newRights, newRightsUri, volume, issue, pageStart, pageEnd);
    }

    /** An author, in the order VIVO ranks them. */
    public record Contributor(String familyName, String givenName, String orcid) {

        /** "Family, Given", the form SHAREOK uses in dc.contributor.author. */
        public String displayName() {
            if (givenName == null || givenName.isBlank()) {
                return familyName;
            }
            return familyName + ", " + givenName;
        }
    }
}
