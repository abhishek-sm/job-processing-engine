package com.abhi.jobengine.service;

import com.abhi.jobengine.exception.PermanentJobFailureException;
import com.abhi.jobengine.exception.TransientJobFailureException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.NonTransientDataAccessException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.TimeoutException;

/**
 * Decides whether a failed attempt is worth retrying. The cause chain is walked from the outside
 * in and the first exception with a known meaning decides:
 * <ul>
 *   <li>retryable: {@link TransientJobFailureException}, Spring's transient/recoverable data access
 *       exceptions and connection failures, I/O errors, timeouts, interruption, and JVM resource
 *       errors such as {@link OutOfMemoryError};</li>
 *   <li>permanent: {@link PermanentJobFailureException} (invalid payload, missing executor),
 *       other non-transient data access errors (constraint violations, bad SQL), and programming
 *       errors such as {@link IllegalArgumentException}, {@link NullPointerException},
 *       {@link ClassCastException}, and other {@link Error}s.</li>
 * </ul>
 * An exception none of these explain is retried: it may be transient, and {@code maxAttempts}
 * bounds the cost. Executors that know better throw one of the two marker exceptions.
 */
@Component
public class JobFailureClassifier {

    public boolean isRetryable(Throwable failure) {
        for (Throwable current = failure; current != null; current = next(current)) {
            Boolean decision = classify(current);
            if (decision != null) {
                return decision;
            }
        }
        return true;
    }

    private static Boolean classify(Throwable ex) {
        if (ex instanceof TransientJobFailureException) {
            return true;
        }
        if (ex instanceof PermanentJobFailureException) {
            return false;
        }
        if (ex instanceof TransientDataAccessException || ex instanceof RecoverableDataAccessException
                || ex instanceof DataAccessResourceFailureException) {
            return true;
        }
        if (ex instanceof NonTransientDataAccessException) {
            return false;
        }
        if (ex instanceof IOException || ex instanceof UncheckedIOException || ex instanceof TimeoutException
                || ex instanceof InterruptedException) {
            return true;
        }
        if (ex instanceof IllegalArgumentException || ex instanceof NullPointerException
                || ex instanceof ClassCastException || ex instanceof UnsupportedOperationException) {
            return false;
        }
        if (ex instanceof VirtualMachineError) {
            return true;
        }
        if (ex instanceof Error) {
            return false;
        }
        return null;
    }

    private static Throwable next(Throwable ex) {
        Throwable cause = ex.getCause();
        return cause == ex ? null : cause;
    }
}
