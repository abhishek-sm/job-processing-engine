package com.abhi.jobengine.exception;

/**
 * A job failure that retrying cannot fix, such as an invalid payload or a missing executor.
 * The job goes straight to {@code FAILED} without using its remaining attempts. Executors throw
 * it (or a subclass) to opt out of retries.
 */
public class PermanentJobFailureException extends RuntimeException {

    public PermanentJobFailureException(String message) {
        super(message);
    }

    public PermanentJobFailureException(String message, Throwable cause) {
        super(message, cause);
    }
}
