package com.abhi.jobengine.exception;

/**
 * A job failure expected to go away on its own, such as a timeout calling another service.
 * The job is retried with backoff while attempts remain. Executors throw it to request a retry
 * explicitly; see {@code JobFailureClassifier} for exceptions that are retried without it.
 */
public class TransientJobFailureException extends RuntimeException {

    public TransientJobFailureException(String message) {
        super(message);
    }

    public TransientJobFailureException(String message, Throwable cause) {
        super(message, cause);
    }
}
