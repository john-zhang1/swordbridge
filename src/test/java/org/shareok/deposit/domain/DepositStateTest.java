package org.shareok.deposit.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.shareok.deposit.domain.DepositState.*;

import org.junit.jupiter.api.Test;

class DepositStateTest {

    @Test
    void mainPathIsAllowedInOrder() {
        DepositState[] path = {DRAFT, VALIDATED, ENTRY_CREATED, FILES_SENT, SUBMITTED, ARCHIVED, LINKED};
        for (int i = 0; i + 1 < path.length; i++) {
            assertThat(path[i].canMoveTo(path[i + 1])).as(path[i] + " -> " + path[i + 1]).isTrue();
        }
    }

    @Test
    void stepsCannotBeSkipped() {
        assertThat(DRAFT.canMoveTo(ENTRY_CREATED)).isFalse();
        assertThat(VALIDATED.canMoveTo(SUBMITTED)).isFalse();
        assertThat(ENTRY_CREATED.canMoveTo(SUBMITTED)).isFalse();
    }

    @Test
    void withdrawOnlyBeforeReviewersHaveIt() {
        for (DepositState s : new DepositState[]{DRAFT, VALIDATED, ENTRY_CREATED, FILES_SENT, FAILED_RETRYABLE,
                FAILED_PERMANENT}) {
            assertThat(s.isWithdrawable()).as(s.name()).isTrue();
        }
        for (DepositState s : new DepositState[]{SUBMITTED, ARCHIVED, LINKED, REJECTED, WITHDRAWN}) {
            assertThat(s.isWithdrawable()).as(s.name()).isFalse();
        }
    }

    @Test
    void failuresResumeOnlyToSendSteps() {
        for (DepositState s : RESUMABLE) {
            assertThat(FAILED_RETRYABLE.canMoveTo(s)).isTrue();
            assertThat(FAILED_PERMANENT.canMoveTo(s)).isTrue();
        }
        assertThat(FAILED_RETRYABLE.canMoveTo(SUBMITTED)).isFalse();
        assertThat(FAILED_RETRYABLE.canMoveTo(DRAFT)).isFalse();
    }

    @Test
    void submittedEndsInArchiveOrRejection() {
        assertThat(SUBMITTED.canMoveTo(ARCHIVED)).isTrue();
        assertThat(SUBMITTED.canMoveTo(REJECTED)).isTrue();
        assertThat(SUBMITTED.canMoveTo(FAILED_RETRYABLE)).isFalse();
    }

    @Test
    void terminalStates() {
        assertThat(LINKED.isTerminal()).isTrue();
        assertThat(REJECTED.isTerminal()).as("staff can put a wrong rejection back in review").isFalse();
        assertThat(REJECTED.canMoveTo(SUBMITTED)).isTrue();
        assertThat(REJECTED.canMoveTo(DRAFT)).isFalse();
        assertThat(WITHDRAWN.isTerminal()).isTrue();
        assertThat(SUBMITTED.isTerminal()).isFalse();
    }
}
