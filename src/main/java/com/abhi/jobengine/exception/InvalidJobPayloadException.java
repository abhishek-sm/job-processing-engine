package com.abhi.jobengine.exception;

import java.util.UUID;

/**
 * The stored payload cannot be turned into the executor's parameter object: unreadable JSON,
 * parameters for a different job type, or values that fail bean validation. Permanent.
 */
public class InvalidJobPayloadException extends PermanentJobFailureException {

    public InvalidJobPayloadException(UUID jobId, String problem) {
        super("Invalid payload for job " + jobId + ": " + problem);
    }
}
