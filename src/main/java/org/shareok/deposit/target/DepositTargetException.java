package org.shareok.deposit.target;

/** A failed target call, classified for the orchestrator. Messages never contain credentials. */
public class DepositTargetException extends RuntimeException {

    private final ErrorClass errorClass;
    private final int httpStatus;

    public DepositTargetException(ErrorClass errorClass, int httpStatus, String message) {
        this(errorClass, httpStatus, message, null);
    }

    public DepositTargetException(ErrorClass errorClass, int httpStatus, String message, Throwable cause) {
        super(message, cause);
        this.errorClass = errorClass;
        this.httpStatus = httpStatus;
    }

    public ErrorClass errorClass() {
        return errorClass;
    }

    /** HTTP status of the failing response, or 0 if none was received. */
    public int httpStatus() {
        return httpStatus;
    }
}
