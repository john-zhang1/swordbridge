package org.shareok.deposit.domain;

public class IllegalTransitionException extends RuntimeException {

    public IllegalTransitionException(DepositState from, DepositState to) {
        super("deposit cannot move from " + from + " to " + to);
    }

    public IllegalTransitionException(String message) {
        super(message);
    }
}
