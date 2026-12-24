package com.abhi.jobengine.service;

import com.abhi.jobengine.config.JobEngineProperties;
import com.abhi.jobengine.dispatcher.JobExecutionCoordinator;
import com.abhi.jobengine.domain.ClaimedJob;
import com.abhi.jobengine.exception.PermanentJobFailureException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * Turns a failed attempt into its next state: RETRY_WAIT with exponential backoff when the
 * failure is retryable and attempts remain, FAILED otherwise. Also supplies the backoff used by
 * recovery for attempts interrupted by a dead worker. This is the one place where a job failure
 * is logged with its stack trace.
 */
@Slf4j
@Service
public class JobRetryService {

    private final JobExecutionCoordinator coordinator;
    private final JobFailureClassifier classifier;
    private final JobEngineProperties.Retry retry;
    private final DoubleSupplier random;

    @Autowired
    public JobRetryService(JobExecutionCoordinator coordinator, JobFailureClassifier classifier,
                           JobEngineProperties properties) {
        this(coordinator, classifier, properties.getRetry(), () -> ThreadLocalRandom.current().nextDouble());
    }

    /** @param random source of values in {@code [0, 1)} for jitter; fixed in tests */
    JobRetryService(JobExecutionCoordinator coordinator, JobFailureClassifier classifier,
                    JobEngineProperties.Retry retry, DoubleSupplier random) {
        this.coordinator = coordinator;
        this.classifier = classifier;
        this.retry = retry;
        this.random = random;
    }

    /**
     * Delay before the attempt after {@code failedAttempt} (1-based):
     * {@code min(maxDelay, initialDelay * multiplier^(failedAttempt - 1))}, then reduced by up to
     * {@code jitterFactor} of itself at random. Jitter only shortens the delay, so the cap holds.
     */
    public long retryDelayMs(int failedAttempt) {
        double exponential = retry.getInitialDelayMs() * Math.pow(retry.getMultiplier(), Math.max(0, failedAttempt - 1));
        double capped = Math.min(exponential, retry.getMaxDelayMs());
        double jittered = capped * (1.0 - retry.getJitterFactor() * random.getAsDouble());
        return Math.max(0L, Math.round(jittered));
    }

    /** Records the outcome of an attempt that threw {@code failure}. */
    public void handleFailure(ClaimedJob job, Throwable failure) {
        String errorMessage = FailureMessages.describe(failure);
        boolean retryable = classifier.isRetryable(failure);

        if (retryable && job.attempt() < job.maxAttempts()) {
            long delayMs = retryDelayMs(job.attempt());
            if (coordinator.completeForRetry(job, delayMs, errorMessage)) {
                log.info("Retry scheduled: jobId={} tenantId={} jobType={} workerId={} attempt={}/{} delayMs={} reason={}",
                        job.id(), job.tenantId(), job.jobType(), job.workerId(), job.attempt(), job.maxAttempts(),
                        delayMs, errorMessage);
                log.debug("Stack trace of retryable failure of job {}", job.id(), failure);
            } else {
                logOwnershipLost(job, "retry");
            }
            return;
        }

        if (!coordinator.completeFailed(job, errorMessage)) {
            logOwnershipLost(job, "failure");
            return;
        }
        if (retryable) {
            log.warn("Retries exhausted, job failed: jobId={} tenantId={} jobType={} workerId={} attempt={}/{} reason={}",
                    job.id(), job.tenantId(), job.jobType(), job.workerId(), job.attempt(), job.maxAttempts(),
                    errorMessage, failure);
        } else if (failure instanceof PermanentJobFailureException) {
            // Expected, explained failure (bad payload, missing executor): no stack trace needed.
            log.warn("Job failed permanently: jobId={} tenantId={} jobType={} workerId={} attempt={}/{} reason={}",
                    job.id(), job.tenantId(), job.jobType(), job.workerId(), job.attempt(), job.maxAttempts(),
                    errorMessage);
        } else {
            log.error("Job failed with a non-retryable error: jobId={} tenantId={} jobType={} workerId={} attempt={}/{}",
                    job.id(), job.tenantId(), job.jobType(), job.workerId(), job.attempt(), job.maxAttempts(), failure);
        }
    }

    private static void logOwnershipLost(ClaimedJob job, String outcome) {
        log.warn("Execution ownership lost, {} not recorded: jobId={} tenantId={} jobType={} workerId={} fencingToken={}",
                outcome, job.id(), job.tenantId(), job.jobType(), job.workerId(), job.fencingToken());
    }
}
