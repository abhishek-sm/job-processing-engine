package com.abhi.jobengine.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static com.abhi.jobengine.domain.JobStatus.CANCELLED;
import static com.abhi.jobengine.domain.JobStatus.FAILED;
import static com.abhi.jobengine.domain.JobStatus.PENDING;
import static com.abhi.jobengine.domain.JobStatus.RETRY_WAIT;
import static com.abhi.jobengine.domain.JobStatus.RUNNING;
import static com.abhi.jobengine.domain.JobStatus.SUCCEEDED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JobStatusTests {

    @Test
    void allowsTheDocumentedLifecycle() {
        assertThat(PENDING.canTransitionTo(RUNNING)).isTrue();
        assertThat(PENDING.canTransitionTo(CANCELLED)).isTrue();
        assertThat(RUNNING.canTransitionTo(SUCCEEDED)).isTrue();
        assertThat(RUNNING.canTransitionTo(RETRY_WAIT)).isTrue();
        assertThat(RUNNING.canTransitionTo(FAILED)).isTrue();
        assertThat(RETRY_WAIT.canTransitionTo(RUNNING)).isTrue();
        // Undoing a claim that was never dispatched.
        assertThat(RUNNING.canTransitionTo(PENDING)).isTrue();
    }

    @Test
    void rejectsShortcutsAndBackwardMoves() {
        assertThat(PENDING.canTransitionTo(SUCCEEDED)).isFalse();
        assertThat(PENDING.canTransitionTo(RETRY_WAIT)).isFalse();
        assertThat(RETRY_WAIT.canTransitionTo(SUCCEEDED)).isFalse();
        assertThat(RUNNING.canTransitionTo(CANCELLED)).isFalse();
        assertThatThrownBy(() -> PENDING.requireTransitionTo(SUCCEEDED))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Illegal job status transition PENDING -> SUCCEEDED");
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"SUCCEEDED", "FAILED", "CANCELLED"})
    void terminalStatusesHaveNoWayOut(JobStatus terminal) {
        assertThat(terminal.isTerminal()).isTrue();
        for (JobStatus target : JobStatus.values()) {
            assertThat(terminal.canTransitionTo(target)).as(terminal + " -> " + target).isFalse();
        }
    }

    @Test
    void activeAndClaimableSetsMatchTheLifecycle() {
        assertThat(JobStatus.ACTIVE).containsExactlyInAnyOrder(PENDING, RETRY_WAIT, RUNNING);
        assertThat(JobStatus.CLAIMABLE).containsExactlyInAnyOrder(PENDING, RETRY_WAIT);
        JobStatus.CLAIMABLE.forEach(status -> assertThat(status.canTransitionTo(RUNNING)).isTrue());
    }
}
