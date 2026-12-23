package org.shareok.deposit.target;

/** How the orchestrator reacts to a failed target call (error table). */
public enum ErrorClass {
    /** Network error, timeout, 502/503/504: back off and retry. */
    RETRYABLE,
    /** The service's own credential or configuration is wrong: pause the whole target and alert. */
    CONFIGURATION,
    /** The depositor (On-Behalf-Of) may not deposit here: permanent, tell the user. */
    AUTHORIZATION,
    /** The repository rejected this request (bad input, too large, unsupported packaging). */
    PERMANENT,
    /**
     * The outcome is unknown. DSpace 9.2 turns every SWORD error document into a bare 500
     * (sword2-server ErrorDocument/Saxon defect), so a 500 may be a rejection or a crash.
     * Reconcile against the Statement before retrying.
     */
    AMBIGUOUS
}
