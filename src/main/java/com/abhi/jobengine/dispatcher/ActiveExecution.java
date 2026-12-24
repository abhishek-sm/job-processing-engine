package com.abhi.jobengine.dispatcher;

import com.abhi.jobengine.domain.ClaimedJob;
import com.abhi.jobengine.executor.JobExecutionContext;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A claimed job between dispatch and the recording of its outcome, as tracked by this instance.
 * Local bookkeeping for heartbeats only; ownership itself is decided by the database.
 */
public final class ActiveExecution {

    private final ClaimedJob job;
    private final AtomicBoolean ownershipLost = new AtomicBoolean();
    private final AtomicBoolean finished = new AtomicBoolean();
    private final JobExecutionContext context;

    public ActiveExecution(ClaimedJob job) {
        this.job = job;
        this.context = new JobExecutionContext(job, ownershipLost::get);
    }

    public ClaimedJob job() {
        return job;
    }

    public JobExecutionContext context() {
        return context;
    }

    /** Called by the heartbeat when the database no longer recognises this claim. */
    void markOwnershipLost() {
        ownershipLost.set(true);
    }

    public boolean isOwnershipLost() {
        return ownershipLost.get();
    }

    /** The executor has returned; stop heartbeating before the outcome is written. */
    public void markFinished() {
        finished.set(true);
    }

    public boolean isFinished() {
        return finished.get();
    }
}
