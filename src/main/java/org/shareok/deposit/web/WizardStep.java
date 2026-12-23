package org.shareok.deposit.web;

/** The wizard's steps, in order (one task per step, each a real page). */
public enum WizardStep {
    DETAILS("details", "Publication details"),
    AUTHORS("authors", "Authors"),
    FILES("files", "Files"),
    RIGHTS("rights", "Licence and permission"),
    REVIEW("review", "Check and submit");

    private final String path;
    private final String title;

    WizardStep(String path, String title) {
        this.path = path;
        this.title = title;
    }

    public String path() {
        return path;
    }

    public String title() {
        return title;
    }

    public int number() {
        return ordinal() + 1;
    }

    public static int count() {
        return values().length;
    }

    /** "Step 2 of 5: Authors", the start of the page title. */
    public String label() {
        return "Step " + number() + " of " + count() + ": " + title;
    }
}
