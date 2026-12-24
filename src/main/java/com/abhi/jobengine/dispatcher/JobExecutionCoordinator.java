package com.abhi.jobengine.dispatcher;

import com.abhi.jobengine.config.JobEngineProperties;
import com.abhi.jobengine.domain.ClaimedJob;
import com.abhi.jobengine.domain.JobStatus;
import com.abhi.jobengine.domain.TenantExecutionLock;
import com.abhi.jobengine.repository.ClaimCandidate;
import com.abhi.jobengine.repository.JobLifecycleRepository;
import com.abhi.jobengine.repository.LockedJob;
import com.abhi.jobengine.repository.TenantExecutionLockRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Database-backed coordination of a tenant's execution slot. Every method is one short
 * transaction that commits before it returns; none is held while a job executes.
 *
 * <p>Each transaction first locks the tenant's {@code tenant_execution_lock} row and only then
 * touches the tenant's job row, so claims, heartbeats, completions and recovery for one tenant
 * are serialised by that row lock, across all instances, and acquire locks in the same order.
 *
 * <p>A claim succeeds only if, inside the transaction: the slot row could be locked without
 * waiting, the slot is free, the job row could be locked without waiting, the job is still
 * PENDING or RETRY_WAIT and due, and no RUNNING or earlier unfinished job of the tenant exists.
 * The worker's capacity is checked by the caller before it attempts a claim.
 */
@Slf4j
@Component
public class JobExecutionCoordinator {

    private final TenantExecutionLockRepository tenantLocks;
    private final JobLifecycleRepository jobs;
    private final TransactionTemplate transactions;
    private final WorkerIdentity worker;
    private final long leaseDurationMs;

    @Autowired
    public JobExecutionCoordinator(TenantExecutionLockRepository tenantLocks, JobLifecycleRepository jobs,
                                   PlatformTransactionManager transactionManager, WorkerIdentity worker,
                                   JobEngineProperties properties) {
        this(tenantLocks, jobs, transactionManager, worker, properties.getLeaseDurationMs());
    }

    /** Also used by tests to act as several workers against one database. */
    public JobExecutionCoordinator(TenantExecutionLockRepository tenantLocks, JobLifecycleRepository jobs,
                                   PlatformTransactionManager transactionManager, WorkerIdentity worker,
                                   long leaseDurationMs) {
        this.tenantLocks = tenantLocks;
        this.jobs = jobs;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setTimeout(30);
        this.worker = worker;
        this.leaseDurationMs = leaseDurationMs;
    }

    public WorkerIdentity worker() {
        return worker;
    }

    /**
     * Claims the candidate and its tenant's slot atomically. Empty if any claim condition fails;
     * the job is then left untouched for a later poll. Present means the claim is committed.
     */
    public Optional<ClaimedJob> tryClaim(ClaimCandidate candidate) {
        Optional<ClaimedJob> claimed = transactions.execute(status -> claim(candidate));
        return claimed != null ? claimed : Optional.empty();
    }

    private Optional<ClaimedJob> claim(ClaimCandidate candidate) {
        Optional<TenantExecutionLock> slot = tenantLocks.lockOrCreate(candidate.tenantId());
        if (slot.isEmpty() || !slot.get().isFree()) {
            log.debug("Claim skipped, tenant slot busy: jobId={} tenantId={}", candidate.jobId(), candidate.tenantId());
            return Optional.empty();
        }
        Optional<LockedJob> locked = jobs.lockSkipLocked(candidate.jobId());
        if (locked.isEmpty()) {
            log.debug("Claim skipped, job gone or locked: jobId={}", candidate.jobId());
            return Optional.empty();
        }
        LockedJob job = locked.get();
        if (!job.status().canTransitionTo(JobStatus.RUNNING) || !job.due()) {
            log.debug("Claim skipped, job no longer eligible: jobId={} status={}", job.id(), job.status());
            return Optional.empty();
        }
        if (jobs.hasJobAhead(job)) {
            log.debug("Claim skipped, job is not its tenant's FIFO head: jobId={} tenantId={}",
                    job.id(), job.tenantId());
            return Optional.empty();
        }
        if (!job.hasAttemptsLeft()) {
            // Only reachable if maxAttempts was lowered while the job waited; would block the tenant.
            jobs.failWithoutAttempt(job, "No attempts left (" + job.attemptCount() + " of "
                    + job.maxAttempts() + " used)");
            log.warn("Job failed without a new attempt, retries exhausted: jobId={} tenantId={} jobType={} attempts={}/{}",
                    job.id(), job.tenantId(), job.jobType(), job.attemptCount(), job.maxAttempts());
            return Optional.empty();
        }

        long fencingToken = tenantLocks.acquire(job.tenantId(), job.id(), worker.id(), job.fencingToken(),
                leaseDurationMs);
        ClaimedJob claimed = jobs.markClaimed(job, worker.id(), fencingToken, leaseDurationMs)
                .orElseThrow(() -> new IllegalStateException("Locked job " + job.id() + " could not be claimed"));
        log.info("Job claimed: jobId={} tenantId={} jobType={} workerId={} attempt={}/{} fencingToken={}",
                claimed.id(), claimed.tenantId(), claimed.jobType(), claimed.workerId(), claimed.attempt(),
                claimed.maxAttempts(), claimed.fencingToken());
        return Optional.of(claimed);
    }

    /** Records that a worker thread has begun the attempt. False if ownership was already lost. */
    public boolean markStarted(ClaimedJob job) {
        return ownedUpdate(job, () -> jobs.markStarted(job, leaseDurationMs));
    }

    /** Heartbeat: extends the slot's and the job's lease. False if ownership was lost. */
    public boolean renewLease(ClaimedJob job) {
        return ownedUpdate(job, () -> jobs.renewLease(job, leaseDurationMs));
    }

    /** RUNNING to SUCCEEDED and frees the slot. False (and no change) if ownership was lost. */
    public boolean completeSucceeded(ClaimedJob job) {
        return finish(job, () -> jobs.markSucceeded(job));
    }

    /** RUNNING to RETRY_WAIT and frees the slot. False (and no change) if ownership was lost. */
    public boolean completeForRetry(ClaimedJob job, long delayMs, String errorMessage) {
        return finish(job, () -> jobs.markRetryWait(job, delayMs, errorMessage));
    }

    /** RUNNING to FAILED and frees the slot. False (and no change) if ownership was lost. */
    public boolean completeFailed(ClaimedJob job, String errorMessage) {
        return finish(job, () -> jobs.markFailed(job, errorMessage));
    }

    /**
     * Undoes a claim that could not be dispatched: the job returns to the status it was claimed
     * from, the attempt is not counted, and the slot is freed. False if ownership was lost.
     */
    public boolean releaseClaim(ClaimedJob job) {
        return finish(job, () -> jobs.revertClaim(job));
    }

    /** Lease-renewing update: slot row first, then the job row; both must still match. */
    private boolean ownedUpdate(ClaimedJob job, BooleanSupplier jobUpdate) {
        return Boolean.TRUE.equals(transactions.execute(status -> {
            if (!tenantLocks.renew(job, leaseDurationMs)) {
                return false;
            }
            if (!jobUpdate.getAsBoolean()) {
                status.setRollbackOnly();
                log.error("Tenant slot owned but job row not RUNNING under this claim; rolled back: {}", job);
                return false;
            }
            return true;
        }));
    }

    /**
     * Ends the claim: frees the slot (only if this claim still holds it) and applies the job
     * transition in the same transaction, so the next job of the tenant becomes claimable exactly
     * when this job's new state is committed.
     */
    private boolean finish(ClaimedJob job, BooleanSupplier jobUpdate) {
        return Boolean.TRUE.equals(transactions.execute(status -> {
            if (!tenantLocks.release(job)) {
                return false;
            }
            if (!jobUpdate.getAsBoolean()) {
                status.setRollbackOnly();
                log.error("Tenant slot owned but job row not RUNNING under this claim; rolled back: {}", job);
                return false;
            }
            return true;
        }));
    }
}
