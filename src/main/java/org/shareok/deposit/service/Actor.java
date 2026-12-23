package org.shareok.deposit.service;

/**
 * Who is acting. {@code id} is the signed-in identity ({@code dspace:<target>:<EPerson uuid>} for a
 * repository account, the campus identity for SSO, the user name for the dev user); {@code repositoryLogin} is the depositor's
 * repository account, sent as On-Behalf-Of; {@code staff} may act on anyone's deposits.
 */
public record Actor(String id, String repositoryLogin, boolean staff, String displayName, String orcid) {

    public static final Actor WORKER = new Actor("system:worker", null, true);

    public Actor(String id, String repositoryLogin, boolean staff) {
        this(id, repositoryLogin, staff, null, null);
    }

    /** "Jane Depositor (ORCID 0000-…; campus id jdoe)", for provenance when the fallback account is used. */
    public String describe() {
        StringBuilder b = new StringBuilder(displayName == null || displayName.isBlank() ? id : displayName);
        b.append(" (");
        if (orcid != null && !orcid.isBlank()) {
            b.append("ORCID ").append(orcid).append("; ");
        }
        if (id.startsWith("dspace:") && repositoryLogin != null) {
            // signed in with a repository account (no collection there): the email says who, not the uuid
            return b.append("repository account ").append(repositoryLogin).append(')').toString();
        }
        return b.append("campus id ").append(id).append(')').toString();
    }
}
