package com.abhi.jobengine.service;

import com.abhi.jobengine.config.JobEngineProperties;
import com.abhi.jobengine.dispatcher.JobExecutionCoordinator;
import com.abhi.jobengine.domain.ClaimedJob;
import com.abhi.jobengine.domain.JobStatus;
import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.exception.InvalidJobPayloadException;
import com.abhi.jobengine.exception.TransientJobFailureException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JobRetryServiceTests {

    private final JobExecutionCoordinator coordinator = mock(JobExecutionCoordinator.class);

    private static JobEngineProperties.Retry retry(long initial, double multiplier, long max, double jitter) {
        JobEngineProperties.Retry retry = new JobEngineProperties.Retry();
        retry.setInitialDelayMs(initial);
        retry.setMultiplier(multiplier);
        retry.setMaxDelayMs(max);
        retry.setJitterFactor(jitter);
        return retry;
    }

    private JobRetryService service(JobEngineProperties.Retry retry, double random) {
        return new JobRetryService(coordinator, new JobFailureClassifier(), retry, () -> random);
    }

    private static ClaimedJob job(int attempt, int maxAttempts) {
        return new ClaimedJob(UUID.randomUUID(), "tenant-a", JobType.GENERATE_REPORT, attempt, maxAttempts, 7L,
                "worker-1", JobStatus.PENDING, "{}");
    }

    @Test
    void backoffGrowsExponentiallyUpToTheCap() {
        JobRetryService service = service(retry(1_000, 2.0, 5_000, 0), 0.5);

        assertThat(service.retryDelayMs(1)).isEqualTo(1_000);
        assertThat(service.retryDelayMs(2)).isEqualTo(2_000);
        assertThat(service.retryDelayMs(3)).isEqualTo(4_000);
        assertThat(service.retryDelayMs(4)).isEqualTo(5_000);
        assertThat(service.retryDelayMs(10)).isEqualTo(5_000);
    }

    @Test
    void jitterOnlyShortensTheDelayByUpToTheConfiguredFraction() {
        JobEngineProperties.Retry retry = retry(1_000, 3.0, 10_000, 0.2);

        assertThat(service(retry, 0.0).retryDelayMs(2)).isEqualTo(3_000);
        assertThat(service(retry, 0.5).retryDelayMs(2)).isEqualTo(2_700);
        assertThat(service(retry, 0.999_999).retryDelayMs(2)).isEqualTo(2_400);
        assertThat(service(retry, 0.999_999).retryDelayMs(5)).as("cap applied before jitter").isEqualTo(8_000);
    }

    @Test
    void retryableFailureWithAttemptsLeftIsScheduledForRetry() {
        ClaimedJob job = job(2, 3);
        when(coordinator.completeForRetry(eq(job), anyLong(), anyString())).thenReturn(true);

        service(retry(1_000, 2.0, 60_000, 0), 0).handleFailure(job, new TransientJobFailureException("timeout"));

        verify(coordinator).completeForRetry(eq(job), eq(2_000L),
                contains("TransientJobFailureException: timeout"));
        verify(coordinator, never()).completeFailed(eq(job), anyString());
    }

    @Test
    void retryableFailureOnTheLastAttemptFailsTheJob() {
        ClaimedJob job = job(3, 3);
        when(coordinator.completeFailed(eq(job), anyString())).thenReturn(true);

        service(retry(1_000, 2.0, 60_000, 0), 0).handleFailure(job, new QueryTimeoutException("slow"));

        verify(coordinator).completeFailed(eq(job), contains("slow"));
        verify(coordinator, never()).completeForRetry(eq(job), anyLong(), anyString());
    }

    @Test
    void permanentFailureFailsTheJobWithoutUsingRemainingAttempts() {
        ClaimedJob job = job(1, 5);
        when(coordinator.completeFailed(eq(job), anyString())).thenReturn(true);

        service(retry(1_000, 2.0, 60_000, 0), 0).handleFailure(job, new InvalidJobPayloadException(job.id(), "bad"));

        verify(coordinator).completeFailed(eq(job), contains("Invalid payload"));
        verify(coordinator, never()).completeForRetry(eq(job), anyLong(), anyString());
    }

    @Test
    void lostOwnershipIsToleratedWithoutThrowing() {
        ClaimedJob job = job(1, 3);
        when(coordinator.completeForRetry(eq(job), anyLong(), anyString())).thenReturn(false);

        service(retry(1_000, 2.0, 60_000, 0), 0).handleFailure(job, new TransientJobFailureException("timeout"));

        verify(coordinator, never()).completeFailed(eq(job), anyString());
    }
}
