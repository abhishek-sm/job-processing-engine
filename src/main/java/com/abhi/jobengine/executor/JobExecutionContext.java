package com.abhi.jobengine.executor;

import com.abhi.jobengine.domain.ClaimedJob;
import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.exception.JobOwnershipLostException;

import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * What an executor knows about the attempt it is running.
 *
 * <p><b>Delivery guarantee: at least once.</b> A worker can pause (GC, network partition) past its
 * lease; recovery then hands the job to another worker while the first may still be running. The
 * engine's fencing checks stop the stale worker from changing the job's state, but they cannot
 * stop it from touching other systems. Executors must therefore be idempotent, for example by
 * keying their writes on {@link #jobId()}, and should pass {@link #fencingToken()} to any
 * resource that can reject writes carrying an older token. Long-running executors should call
 * {@link #ensureOwnership()} between units of work.
 */
public final class JobExecutionContext {

    private final ClaimedJob job;
    private final BooleanSupplier ownershipLost;

    public JobExecutionContext(ClaimedJob job, BooleanSupplier ownershipLost) {
        this.job = job;
        this.ownershipLost = ownershipLost;
    }

    public UUID jobId() {
        return job.id();
    }

    public String tenantId() {
        return job.tenantId();
    }

    public JobType jobType() {
        return job.jobType();
    }

    /** 1-based number of this attempt. */
    public int attempt() {
        return job.attempt();
    }

    public int maxAttempts() {
        return job.maxAttempts();
    }

    /** Increases with every claim of any job of this tenant; a newer token supersedes an older one. */
    public long fencingToken() {
        return job.fencingToken();
    }

    public String workerId() {
        return job.workerId();
    }

    /** Whether a heartbeat found that this worker no longer owns the job. */
    public boolean isOwnershipLost() {
        return ownershipLost.getAsBoolean();
    }

    /** Throws {@link JobOwnershipLostException} if ownership was lost. */
    public void ensureOwnership() {
        if (isOwnershipLost()) {
            throw new JobOwnershipLostException(job.id(), job.fencingToken());
        }
    }

    @Override
    public String toString() {
        return "JobExecutionContext[" + job + "]";
    }
}
