package org.shareok.deposit.service;

import java.util.List;

/** Lets tests in other packages build and script the service package's fake target. */
public final class FakeTargetAccess {

    private FakeTargetAccess() {
    }

    public static FakeDepositTarget newFakeTarget() {
        return new FakeDepositTarget();
    }

    public static void resetTarget(FakeDepositTarget t) {
        t.reset();
    }

    /** The next call of this kind to the repository fails (nothing takes effect). */
    public static void failNext(FakeDepositTarget t, FakeDepositTarget.Op op, org.shareok.deposit.target.ErrorClass ec) {
        t.failNext(op, ec, false);
    }

    public static void depositorCollections(FakeDepositTarget t, String login, List<java.net.URI> collections) {
        t.depositorCollections.put(login, collections);
    }

    public static void unknownDepositor(FakeDepositTarget t, String login) {
        t.unknownDepositors.add(login);
    }
}
