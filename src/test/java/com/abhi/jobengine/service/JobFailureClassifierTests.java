package com.abhi.jobengine.service;

import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.exception.InvalidJobPayloadException;
import com.abhi.jobengine.exception.NoJobExecutorException;
import com.abhi.jobengine.exception.PermanentJobFailureException;
import com.abhi.jobengine.exception.TransientJobFailureException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

class JobFailureClassifierTests {

    private final JobFailureClassifier classifier = new JobFailureClassifier();

    @Test
    void retriesTransientFailures() {
        assertThat(classifier.isRetryable(new TransientJobFailureException("x"))).isTrue();
        assertThat(classifier.isRetryable(new QueryTimeoutException("x"))).isTrue();
        assertThat(classifier.isRetryable(new CannotAcquireLockException("x"))).isTrue();
        assertThat(classifier.isRetryable(new CannotGetJdbcConnectionException("x"))).isTrue();
        assertThat(classifier.isRetryable(new UncheckedIOException(new IOException("x")))).isTrue();
        assertThat(classifier.isRetryable(new TimeoutException("x"))).isTrue();
        assertThat(classifier.isRetryable(new InterruptedException("x"))).isTrue();
        assertThat(classifier.isRetryable(new OutOfMemoryError("x"))).isTrue();
    }

    @Test
    void doesNotRetryPermanentFailures() {
        assertThat(classifier.isRetryable(new PermanentJobFailureException("x"))).isFalse();
        assertThat(classifier.isRetryable(new InvalidJobPayloadException(UUID.randomUUID(), "x"))).isFalse();
        assertThat(classifier.isRetryable(new NoJobExecutorException(JobType.GENERATE_REPORT))).isFalse();
        assertThat(classifier.isRetryable(new DataIntegrityViolationException("x"))).isFalse();
        assertThat(classifier.isRetryable(new IllegalArgumentException("x"))).isFalse();
        assertThat(classifier.isRetryable(new NullPointerException("x"))).isFalse();
        assertThat(classifier.isRetryable(new AssertionError("x"))).isFalse();
    }

    @Test
    void theOutermostRecognisedExceptionDecides() {
        assertThat(classifier.isRetryable(new RuntimeException("wrapper", new QueryTimeoutException("x")))).isTrue();
        assertThat(classifier.isRetryable(new RuntimeException("wrapper", new IllegalArgumentException("x")))).isFalse();
        assertThat(classifier.isRetryable(new PermanentJobFailureException("give up", new QueryTimeoutException("x"))))
                .isFalse();
    }

    @Test
    void retriesUnrecognisedExceptions() {
        assertThat(classifier.isRetryable(new RuntimeException("unknown"))).isTrue();
        assertThat(classifier.isRetryable(new Exception("unknown"))).isTrue();
    }
}
