package org.shareok.deposit.service;

/** Neither the researcher nor the designated fallback account may deposit to any collection. */
public class CannotDepositException extends RuntimeException {
    public CannotDepositException(String message) {
        super(message);
    }
}
