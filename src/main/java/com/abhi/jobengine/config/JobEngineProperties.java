package com.abhi.jobengine.config;

import com.abhi.jobengine.dto.CreateJobRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Typed {@code job-engine.*} settings, validated at startup (an invalid value fails the context).
 * Durations are in milliseconds.
 */
@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "job-engine")
public class JobEngineProperties {

    /**
     * Whether this instance polls, executes and recovers jobs. When false the REST API still
     * works and jobs stay queued in the database. Useful for maintenance and tests.
     */
    private boolean enabled = true;

    /**
     * Identity this instance writes into {@code locked_by}. Blank means generated from host name,
     * process id and a random suffix (stable for the lifetime of the process).
     */
    @Size(max = 255)
    private String workerId;

    /** Delay between the end of one poll and the start of the next. */
    @Min(10)
    private long pollingIntervalMs = 30_000;

    /** Delay before the first poll and recovery pass after startup. */
    @Min(0)
    private long initialDelayMs = 5_000;

    /** Worker threads, which is also the number of jobs this instance runs at once. */
    @Min(1)
    @Max(1_000)
    private int workerPoolSize = 10;

    /**
     * Bound of the worker pool's hand-off queue. The poller only claims as many jobs as there are
     * free workers, so the queue only absorbs the short window in which a finishing worker has
     * released its slot but not yet returned to the pool. A value of at least
     * {@code worker-pool-size} means submissions are only rejected during shutdown.
     */
    @Min(1)
    @Max(10_000)
    private int queueCapacity = 10;

    /** Upper bound on jobs claimed in one poll. */
    @Min(1)
    @Max(1_000)
    private int maxJobsPerPoll = 10;

    /** {@code maxAttempts} for submissions that do not specify one. */
    @Min(1)
    @Max(CreateJobRequest.MAX_MAX_ATTEMPTS)
    private int defaultMaxAttempts = 3;

    /** How often a running job's lease is renewed. */
    @Min(50)
    private long heartbeatIntervalMs = 10_000;

    /** How long a lease lasts without renewal before recovery may reclaim the job. */
    @Min(100)
    private long leaseDurationMs = 60_000;

    /** Delay between recovery passes for expired leases. */
    @Min(10)
    private long recoveryIntervalMs = 30_000;

    /** Upper bound on tenants handled in one recovery pass. */
    @Min(1)
    @Max(10_000)
    private int recoveryBatchSize = 100;

    /** How long shutdown waits for running jobs before interrupting them. */
    @Min(0)
    private long shutdownTimeoutMs = 30_000;

    @Valid
    @NotNull
    private Retry retry = new Retry();

    @AssertTrue(message = "lease-duration-ms must be at least twice heartbeat-interval-ms, "
            + "so one delayed heartbeat does not lose the lease")
    public boolean isLeaseLongEnoughForHeartbeat() {
        return leaseDurationMs >= 2 * heartbeatIntervalMs;
    }

    /** Exponential backoff between attempts: {@code initial * multiplier^(attempt-1)}, capped. */
    @Getter
    @Setter
    public static class Retry {

        /** Delay after the first failed attempt. */
        @Min(0)
        private long initialDelayMs = 5_000;

        /** Cap on the delay, applied before jitter. */
        @Min(0)
        private long maxDelayMs = 300_000;

        /** Growth factor per attempt. */
        @DecimalMin("1.0")
        @DecimalMax("100.0")
        private double multiplier = 2.0;

        /**
         * Fraction of the delay that is randomised: the actual delay is uniformly distributed in
         * {@code [delay * (1 - jitterFactor), delay]}. 0 disables jitter.
         */
        @DecimalMin("0.0")
        @DecimalMax("1.0")
        private double jitterFactor = 0.1;

        @AssertTrue(message = "retry.max-delay-ms must not be less than retry.initial-delay-ms")
        public boolean isMaxDelayNotBelowInitialDelay() {
            return maxDelayMs >= initialDelayMs;
        }
    }
}
