package com.abhi.jobengine.exception;

import java.util.UUID;

/**
 * This worker no longer owns the job: its lease expired and the job was recovered, possibly
 * re-claimed by another worker under a newer fencing token. Thrown by
 * {@code JobExecutionContext.ensureOwnership()} so long-running executors can stop early.
 */
public class JobOwnershipLostException extends RuntimeException {

    public JobOwnershipLostException(UUID jobId, long fencingToken) {
        super("Ownership of job " + jobId + " (fencing token " + fencingToken + ") was lost");
    }
}
