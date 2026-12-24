package com.abhi.jobengine.repository;

import com.abhi.jobengine.domain.JobStatus;
import com.abhi.jobengine.domain.JobType;

import java.util.UUID;

/**
 * The scheduling columns of a job row, read under a row lock inside an engine transaction.
 *
 * @param due          {@code next_run_at <= now()} by the database clock
 * @param leaseExpired {@code lease_until} is null or in the past by the database clock
 */
public record LockedJob(
        UUID id,
        String tenantId,
        JobStatus status,
        JobType jobType,
        int attemptCount,
        int maxAttempts,
        long fencingToken,
        long submissionSeq,
        String lockedBy,
        boolean due,
        boolean leaseExpired) {

    public boolean hasAttemptsLeft() {
        return attemptCount < maxAttempts;
    }
}
