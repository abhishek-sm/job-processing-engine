package com.abhi.jobengine.domain;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Lifecycle state of a {@link Job}, and the single definition of which state changes are legal.
 *
 * <p>Persisted by name ({@code EnumType.STRING}) in {@code jobs.job_status}. The database
 * check constraint {@code ck_jobs_job_status} lists the same values, so adding a status
 * requires a new migration.
 *
 * <pre>
 * PENDING ──claim──▶ RUNNING ──success──▶ SUCCEEDED
 *    │                 │ ▲ │
 *    │      retryable  │ │ └──permanent failure / attempts exhausted──▶ FAILED
 *    │      failure or ▼ │claim
 *    │   lease expiry  RETRY_WAIT
 *    └──cancel──▶ CANCELLED
 * </pre>
 * Plus two bookkeeping edges: RUNNING back to the status it was claimed from (PENDING or
 * RETRY_WAIT) when a claimed job could not be handed to a worker, and PENDING/RETRY_WAIT to
 * FAILED when a job is found with no attempts left (for example after its limit was lowered).
 */
public enum JobStatus {

    /** Waiting to be picked up by a worker. */
    PENDING,

    /** Claimed by a worker and currently executing. */
    RUNNING,

    /** Failed with a retryable error; eligible again once {@code nextRunAt} has passed. */
    RETRY_WAIT,

    /** Completed successfully. Terminal. */
    SUCCEEDED,

    /** Exhausted its attempts or failed with a non-retryable error. Terminal. */
    FAILED,

    /** Cancelled before completion. Terminal. */
    CANCELLED;

    private static final Map<JobStatus, Set<JobStatus>> TRANSITIONS = new EnumMap<>(JobStatus.class);

    static {
        TRANSITIONS.put(PENDING, EnumSet.of(RUNNING, CANCELLED, FAILED));
        TRANSITIONS.put(RUNNING, EnumSet.of(SUCCEEDED, RETRY_WAIT, FAILED, PENDING));
        TRANSITIONS.put(RETRY_WAIT, EnumSet.of(RUNNING, FAILED));
        TRANSITIONS.put(SUCCEEDED, EnumSet.noneOf(JobStatus.class));
        TRANSITIONS.put(FAILED, EnumSet.noneOf(JobStatus.class));
        TRANSITIONS.put(CANCELLED, EnumSet.noneOf(JobStatus.class));
    }

    /** Unfinished statuses. The earliest unfinished job of a tenant is its FIFO head. */
    public static final Set<JobStatus> ACTIVE = Collections.unmodifiableSet(EnumSet.of(PENDING, RETRY_WAIT, RUNNING));

    /** Statuses a worker may claim a job from. */
    public static final Set<JobStatus> CLAIMABLE = Collections.unmodifiableSet(EnumSet.of(PENDING, RETRY_WAIT));

    /** Whether no further state transitions are expected. */
    public boolean isTerminal() {
        return this == SUCCEEDED || this == FAILED || this == CANCELLED;
    }

    public boolean canTransitionTo(JobStatus target) {
        return TRANSITIONS.get(this).contains(target);
    }

    /** Throws if {@code this -> target} is not a legal transition. */
    public void requireTransitionTo(JobStatus target) {
        if (!canTransitionTo(target)) {
            throw new IllegalStateException("Illegal job status transition " + this + " -> " + target);
        }
    }

    /** Names of the given statuses, for binding to SQL {@code IN (...)} parameters. */
    public static List<String> names(Set<JobStatus> statuses) {
        return statuses.stream().map(Enum::name).toList();
    }
}
