package org.shareok.deposit.service;

import java.util.List;

public class ValidationFailedException extends RuntimeException {

    private final List<DepositValidator.Problem> problems;

    public ValidationFailedException(List<DepositValidator.Problem> problems) {
        super(problems.size() + " problem(s) must be fixed before submitting");
        this.problems = List.copyOf(problems);
    }

    public List<DepositValidator.Problem> problems() {
        return problems;
    }
}
