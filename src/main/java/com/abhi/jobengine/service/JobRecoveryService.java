package com.abhi.jobengine.service;

import com.abhi.jobengine.config.JobEngineProperties;
import com.abhi.jobengine.dispatcher.JobEngineLifecycle;
import com.abhi.jobengine.domain.JobStatus;
import com.abhi.jobengine.domain.TenantExecutionLock;
import com.abhi.jobengine.repository.JobLifecycleRepository;
import com.abhi.jobengine.repository.LockedJob;
import com.abhi.jobengine.repository.TenantExecutionLockRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Ends attempts whose worker stopped heartbeating (crashed, hung, or partitioned) and frees the
 * tenant slot it held. Runs every {@code recovery-interval-ms} on every instance while the
 * application is up, not only at startup.
 *
 * <p>Each tenant is recovered in its own short transaction that locks the tenant's slot row with
 * {@code SKIP LOCKED}, so concurrent recoverers on other instances skip it, and every heartbeat,
 * completion and claim for that tenant is serialised against it. Inside, expiry is re-checked
 * against the database clock, and a job is only changed if it is still RUNNING under the
 * fencing token that was read. A renewed lease (heartbeat won the race) is left alone; a
 * completed job (completion won) is no longer RUNNING. Running a pass twice changes nothing.
 *
 * <p>An interrupted attempt has been counted, so it goes to RETRY_WAIT with the usual backoff if
 * attempts remain, otherwise to FAILED. Ownership columns are cleared, which makes every later
 * write from the old worker (heartbeat, success, failure) match no row.
 */
@Slf4j
@Service
public class JobRecoveryService {

    private final TenantExecutionLockRepository tenantLocks;
    private final JobLifecycleRepository jobs;
    private final JobRetryService retryService;
    private final JobEngineLifecycle lifecycle;
    private final TransactionTemplate transactions;
    private final int batchSize;

    public JobRecoveryService(TenantExecutionLockRepository tenantLocks, JobLifecycleRepository jobs,
                              JobRetryService retryService, JobEngineLifecycle lifecycle,
                              PlatformTransactionManager transactionManager, JobEngineProperties properties) {
        this.tenantLocks = tenantLocks;
        this.jobs = jobs;
        this.retryService = retryService;
        this.lifecycle = lifecycle;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setTimeout(30);
        this.batchSize = properties.getRecoveryBatchSize();
    }

    @Scheduled(fixedDelayString = "${job-engine.recovery-interval-ms:30000}",
            initialDelayString = "${job-engine.initial-delay-ms:5000}")
    public void scheduledRecovery() {
        if (!lifecycle.isRunning()) {
            return;
        }
        try {
            recoverOnce();
        } catch (RuntimeException ex) {
            log.error("Recovery pass failed; retrying at the next interval", ex);
        }
    }

    /** One recovery pass. Returns the number of attempts ended. Public so tests can drive it. */
    public int recoverOnce() {
        int recovered = 0;
        for (String tenantId : jobs.findTenantsNeedingRecovery(batchSize)) {
            try {
                Integer count = transactions.execute(status -> recoverTenant(tenantId));
                recovered += count != null ? count : 0;
            } catch (RuntimeException ex) {
                log.error("Recovery failed for tenantId={}", tenantId, ex);
            }
        }
        return recovered;
    }

    private int recoverTenant(String tenantId) {
        Optional<TenantExecutionLock> locked = tenantLocks.lockOrCreate(tenantId);
        if (locked.isEmpty()) {
            return 0; // Being changed right now (claim, heartbeat, completion or another recoverer).
        }
        TenantExecutionLock slot = locked.get();
        int recovered = 0;
        UUID validOwner = null;

        if (!slot.isFree() && slot.leaseExpired()) {
            Optional<LockedJob> job = jobs.lock(slot.jobId());
            if (job.isPresent() && job.get().status() == JobStatus.RUNNING
                    && job.get().fencingToken() == slot.fencingToken()) {
                recovered += endAttempt(job.get(), "Lease of worker " + slot.lockedBy() + " expired");
            } else {
                log.warn("Released stale tenant slot: tenantId={} jobId={} workerId={} fencingToken={}",
                        tenantId, slot.jobId(), slot.lockedBy(), slot.fencingToken());
            }
            tenantLocks.releaseExpired(tenantId, slot.jobId(), slot.fencingToken());
        } else if (!slot.isFree()) {
            validOwner = slot.jobId();
        }

        // RUNNING jobs not covered by a valid slot lease (should not exist; repaired defensively).
        for (LockedJob orphan : jobs.lockExpiredRunningJobs(tenantId, validOwner)) {
            recovered += endAttempt(orphan, "Worker " + orphan.lockedBy() + " no longer holds the tenant slot");
        }
        return recovered;
    }

    private int endAttempt(LockedJob job, String reason) {
        log.warn("Lease expired, recovering job: jobId={} tenantId={} staleWorkerId={} fencingToken={} reason={}",
                job.id(), job.tenantId(), job.lockedBy(), job.fencingToken(), reason);
        boolean retry = job.hasAttemptsLeft();
        JobStatus target = retry ? JobStatus.RETRY_WAIT : JobStatus.FAILED;
        long delayMs = retry ? retryService.retryDelayMs(job.attemptCount()) : 0L;
        String errorMessage = FailureMessages.bound(reason + " during attempt " + job.attemptCount() + " of "
                + job.maxAttempts() + "; the attempt was interrupted");
        if (!jobs.recoverAttempt(job, target, delayMs, errorMessage)) {
            return 0;
        }
        if (retry) {
            log.info("Recovery performed, retry scheduled: jobId={} tenantId={} jobType={} staleWorkerId={} "
                            + "attempt={}/{} fencingToken={} delayMs={}",
                    job.id(), job.tenantId(), job.jobType(), job.lockedBy(), job.attemptCount(), job.maxAttempts(),
                    job.fencingToken(), delayMs);
        } else {
            log.warn("Recovery performed, retries exhausted, job failed: jobId={} tenantId={} jobType={} "
                            + "staleWorkerId={} attempt={}/{} fencingToken={}",
                    job.id(), job.tenantId(), job.jobType(), job.lockedBy(), job.attemptCount(), job.maxAttempts(),
                    job.fencingToken());
        }
        return 1;
    }
}
