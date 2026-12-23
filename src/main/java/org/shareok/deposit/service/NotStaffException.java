package org.shareok.deposit.service;

/** Only library staff ({@code deposit.authorization.staff-logins}) may do this. */
public class NotStaffException extends RuntimeException {
    public NotStaffException() {
        super("only library staff may do this");
    }
}
