package com.abhi.jobengine.dispatcher;

import com.abhi.jobengine.config.JobEngineProperties;
import com.abhi.jobengine.domain.ClaimedJob;
import com.abhi.jobengine.domain.JobStatus;
import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.service.JobExecutionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Worker pool and backpressure, without a database (claims are mocked). */
class JobDispatcherTests {

    private final JobExecutionService executionService = mock(JobExecutionService.class);
    private final JobExecutionCoordinator coordinator = mock(JobExecutionCoordinator.class);
    private final JobHeartbeatScheduler heartbeats = new JobHeartbeatScheduler(coordinator, quietHeartbeat());
    private final List<String> executionThreads = new CopyOnWriteArrayList<>();

    private static JobEngineProperties quietHeartbeat() {
        JobEngineProperties properties = new JobEngineProperties();
        properties.setHeartbeatIntervalMs(60_000);
        return properties;
    }

    private static ClaimedJob job() {
        return new ClaimedJob(UUID.randomUUID(), "tenant-" + UUID.randomUUID(), JobType.GENERATE_REPORT, 1, 3, 1L,
                "worker-1", JobStatus.PENDING, "{}");
    }

    @AfterEach
    void stopHeartbeat() {
        heartbeats.destroy();
    }

    @Test
    void reservesNoMoreSlotsThanThereAreWorkers() {
        JobDispatcher dispatcher = new JobDispatcher(executionService, coordinator, heartbeats, 2, 2, 1_000);

        assertThat(dispatcher.tryReserve()).isTrue();
        assertThat(dispatcher.tryReserve()).isTrue();
        assertThat(dispatcher.tryReserve()).isFalse();
        assertThat(dispatcher.availableCapacity()).isZero();
        dispatcher.cancelReservation();
        assertThat(dispatcher.tryReserve()).isTrue();
        dispatcher.shutdown();
    }

    @Test
    void executesOnWorkerThreadsAndFreesTheSlotAfterwards() throws Exception {
        JobDispatcher dispatcher = new JobDispatcher(executionService, coordinator, heartbeats, 1, 1, 1_000);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            executionThreads.add(Thread.currentThread().getName());
            release.await(10, TimeUnit.SECONDS);
            return null;
        }).when(executionService).execute(any());

        assertThat(dispatcher.tryReserve()).isTrue();
        assertThat(dispatcher.dispatch(job())).isTrue();
        await().atMost(5, TimeUnit.SECONDS).until(() -> executionThreads.size() == 1);
        assertThat(dispatcher.tryReserve()).as("the only worker is busy").isFalse();
        assertThat(heartbeats.activeExecutions()).hasSize(1);

        release.countDown();
        await().atMost(5, TimeUnit.SECONDS).until(() -> dispatcher.availableCapacity() == 1);
        assertThat(executionThreads).singleElement().asString()
                .startsWith("job-worker-").isNotEqualTo(Thread.currentThread().getName());
        assertThat(heartbeats.activeExecutions()).isEmpty();
        dispatcher.shutdown();
    }

    @Test
    void rejectedJobIsReleasedInsteadOfRunningOnTheCallingThread() {
        JobDispatcher dispatcher = new JobDispatcher(executionService, coordinator, heartbeats, 1, 1, 1_000);
        dispatcher.shutdown();
        ClaimedJob job = job();
        when(coordinator.releaseClaim(job)).thenReturn(true);

        assertThat(dispatcher.tryReserve()).as("no new reservations once shut down").isFalse();
        assertThat(dispatcher.dispatch(job)).isFalse();

        verify(coordinator).releaseClaim(job);
        verify(executionService, never()).execute(any());
        assertThat(heartbeats.activeExecutions()).isEmpty();
    }

    @Test
    void shutdownReleasesClaimsThatNeverStarted() throws Exception {
        JobDispatcher dispatcher = new JobDispatcher(executionService, coordinator, heartbeats, 1, 1, 200);
        CountDownLatch running = new CountDownLatch(1);
        doAnswer(invocation -> {
            running.countDown();
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt(); // interrupted by shutdownNow after the timeout
            }
            return null;
        }).when(executionService).execute(any());
        ClaimedJob runningJob = job();
        ClaimedJob queuedJob = job();

        dispatcher.dispatch(runningJob);
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
        dispatcher.dispatch(queuedJob); // waits in the hand-off queue behind the busy worker
        dispatcher.shutdown();

        verify(coordinator).releaseClaim(queuedJob);
        verify(coordinator, never()).releaseClaim(runningJob);
    }
}
