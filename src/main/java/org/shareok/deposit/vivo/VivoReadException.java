package org.shareok.deposit.vivo;

import org.shareok.deposit.target.ErrorClass;

/** A failed VIVO call, classified like target errors. Messages never contain the VIVO password. */
public class VivoReadException extends RuntimeException {

    private final ErrorClass errorClass;
    private final int httpStatus;

    public VivoReadException(ErrorClass errorClass, int httpStatus, String message, Throwable cause) {
        super(message, cause);
        this.errorClass = errorClass;
        this.httpStatus = httpStatus;
    }

    public ErrorClass errorClass() {
        return errorClass;
    }

    public int httpStatus() {
        return httpStatus;
    }
}
