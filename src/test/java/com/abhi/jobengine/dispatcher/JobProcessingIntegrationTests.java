package com.abhi.jobengine.dispatcher;

import com.abhi.jobengine.domain.ClaimedJob;
import com.abhi.jobengine.domain.JobStatus;
import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.exception.PermanentJobFailureException;
import com.abhi.jobengine.exception.TransientJobFailureException;
import com.abhi.jobengine.executor.JobExecutorRegistry;
import com.abhi.jobengine.repository.ClaimCandidate;
import com.abhi.jobengine.service.JobExecutionService;
import com.abhi.jobengine.service.JobPayloadResolver;
import com.abhi.jobengine.service.JobRetryService;
import com.abhi.jobengine.support.EngineIntegrationTest;
import com.abhi.jobengine.support.ScriptedExecutionHook.Invocation;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Polling, dispatch and execution end to end: {@link JobPoller#pollOnce()} claims, the worker
 * pool ({@value EngineIntegrationTest#WORKER_POOL_SIZE} threads) runs the placeholder executors,
 * and outcomes are written back. The scripted hook stands in for job work.
 */
class JobProcessingIntegrationTests extends EngineIntegrationTest {

    @Autowired
    private JobPoller poller;

    @Autowired
    private JobExecutionCoordinator coordinator;

    @Autowired
    private JobExecutionService executionService;

    @Autowired
    private JobPayloadResolver payloadResolver;

    @Autowired
    private JobRetryService retryService;

    @Test
    void discoversPendingJobAndExecutesItAsynchronouslyOnAWorkerThread() throws Exception {
        String tenant = tenant();
        UUID job = submit(tenant, JobType.GENERATE_REPORT);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        hook.script(job, context -> {
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
        });

        assertThat(poller.pollOnce()).isEqualTo(1); // returns while the job is still executing
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(status(job)).isEqualTo(JobStatus.RUNNING);
        assertThat(row(job).get("started_at")).isNotNull();

        release.countDown();
        awaitStatus(job, JobStatus.SUCCEEDED);
        Invocation invocation = hook.invocationsOf(job).getFirst();
        assertThat(invocation.threadName()).startsWith("job-worker-").isNotEqualTo(Thread.currentThread().getName());
        assertThat(invocation.attempt()).isEqualTo(1);
        assertThat(slotOwner(tenant)).isNull();
    }

    @Test
    void runsJobsOfDifferentTenantsConcurrently() {
        UUID a = submit(tenant(), JobType.GENERATE_REPORT);
        UUID b = submit(tenant(), JobType.UPDATE_CUSTOMERS);
        // Each job only finishes once both are inside their executor at the same time.
        CyclicBarrier bothRunning = new CyclicBarrier(2);
        hook.scriptDefault(context -> bothRunning.await(10, TimeUnit.SECONDS));

        assertThat(poller.pollOnce()).isEqualTo(2);

        awaitStatus(a, JobStatus.SUCCEEDED);
        awaitStatus(b, JobStatus.SUCCEEDED);
        assertThat(attemptCount(a)).isEqualTo(1);
        assertThat(attemptCount(b)).isEqualTo(1);
        assertThat(hook.maxConcurrentExecutions()).isEqualTo(2);
    }

    @Test
    void runsEachTenantsJobsOneAtATimeInSubmissionOrder() {
        String tenantA = tenant();
        String tenantB = tenant();
        List<UUID> jobsA = new ArrayList<>();
        List<UUID> jobsB = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            jobsA.add(submit(tenantA, JobType.values()[i]));
            jobsB.add(submit(tenantB, JobType.values()[3 - i]));
        }
        hook.scriptDefault(context -> Thread.sleep(20));

        await().atMost(TIMEOUT).until(() -> {
            poller.pollOnce();
            return jdbc.queryForObject("SELECT count(*) FROM jobs WHERE job_status = 'SUCCEEDED'", Integer.class) == 8;
        });

        assertThat(hook.executionOrder(tenantA)).isEqualTo(jobsA);
        assertThat(hook.executionOrder(tenantB)).isEqualTo(jobsB);
        assertThat(hook.tenantOverlapObserved()).isFalse();
    }

    @Test
    void claimsNoMoreJobsThanThereAreFreeWorkers() throws Exception {
        List<UUID> jobs = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            jobs.add(submit(tenant(), JobType.RECONCILE_TRANSACTIONS));
        }
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(WORKER_POOL_SIZE);
        hook.scriptDefault(context -> {
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
        });

        assertThat(poller.pollOnce()).isEqualTo(WORKER_POOL_SIZE);
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(dispatcher.availableCapacity()).isZero();
        assertThat(poller.pollOnce()).as("full pool: nothing more is claimed").isZero();
        assertThat(runningJobs()).isEqualTo(WORKER_POOL_SIZE);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM jobs WHERE job_status = 'PENDING' AND locked_by IS NULL",
                Integer.class)).as("excess jobs stay unclaimed in the database").isEqualTo(3);

        release.countDown();
        await().atMost(TIMEOUT).until(() -> {
            poller.pollOnce();
            return jobs.stream().allMatch(id -> status(id) == JobStatus.SUCCEEDED);
        });
        assertThat(hook.maxConcurrentExecutions()).isEqualTo(WORKER_POOL_SIZE);
        assertThat(hook.invocations()).extracting(Invocation::threadName).allMatch(name -> name.startsWith("job-worker-"));
    }

    @Test
    void retriesTransientFailuresWithGrowingCappedBackoff() {
        String tenant = tenant();
        UUID job = submit(tenant, JobType.UPDATE_CUSTOMERS, 4);
        hook.script(job, context -> {
            if (context.attempt() < 4) {
                throw new TransientJobFailureException("downstream timeout on attempt " + context.attempt());
            }
        });

        // initial 300 ms, x2 per attempt, capped at 1000 ms, no jitter.
        long[] expectedDelays = {300, 600, 1_000};
        OffsetDateTime previousDueAt = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            OffsetDateTime dueAt = runAttemptAndAwaitRetryWait(job, attempt);
            if (previousDueAt != null) {
                assertThat(startedAt(job)).as("attempt " + attempt + " started only once due").isAfterOrEqualTo(previousDueAt);
            }
            assertThat(scheduledDelayMs(job)).as("delay after attempt " + attempt).isEqualTo(expectedDelays[attempt - 1]);
            assertThat(row(job).get("error_message").toString())
                    .contains("TransientJobFailureException", "attempt " + attempt);
            assertThat(slotOwner(tenant)).isNull();
            previousDueAt = dueAt;
        }
        awaitPolledUntil(job, JobStatus.SUCCEEDED);
        assertThat(startedAt(job)).isAfterOrEqualTo(previousDueAt);
        assertThat(attemptCount(job)).isEqualTo(4);
        assertThat(hook.invocationsOf(job)).extracting(Invocation::attempt).containsExactly(1, 2, 3, 4);
    }

    @Test
    void exhaustedRetriesFailTheJobAndUnblockTheTenant() {
        String tenant = tenant();
        UUID first = submit(tenant, JobType.GENERATE_REPORT, 2);
        UUID second = submit(tenant, JobType.GENERATE_REPORT);
        hook.script(first, context -> {
            throw new TransientJobFailureException("still unavailable");
        });

        runAttemptAndAwaitRetryWait(first, 1);
        assertThat(status(second)).as("waits behind the retrying head").isEqualTo(JobStatus.PENDING);
        makeDue(first);
        awaitPolledUntil(first, JobStatus.FAILED);

        assertThat(attemptCount(first)).isEqualTo(2);
        assertThat(row(first).get("completed_at")).isNotNull();
        assertThat(row(first).get("error_message").toString()).contains("still unavailable");
        awaitPolledUntil(second, JobStatus.SUCCEEDED);
    }

    @Test
    void permanentFailureIsNotRetried() {
        UUID job = submit(tenant(), JobType.AGGREGATE_DAILY_METRICS, 3);
        hook.script(job, context -> {
            throw new PermanentJobFailureException("unknown metric type");
        });

        awaitPolledUntil(job, JobStatus.FAILED);

        assertThat(attemptCount(job)).isEqualTo(1);
        assertThat(hook.invocationsOf(job)).hasSize(1);
        assertThat(row(job).get("error_message").toString()).contains("unknown metric type");
    }

    @Test
    void malformedOrMismatchedPayloadsFailPermanentlyWithoutExecuting() {
        UUID wrongType = insertRaw(tenant(), JobType.GENERATE_REPORT,
                "{\"updateCustomersParameters\": {\"batchSize\": 5, \"updateType\": \"X\"}}");
        UUID invalidValues = insertRaw(tenant(), JobType.GENERATE_REPORT,
                "{\"generateReportParameters\": {\"reportType\": \"\", \"format\": \"CSV\", "
                        + "\"startDate\": \"2026-02-01\", \"endDate\": \"2026-01-01\"}}");
        UUID unreadable = insertRaw(tenant(), JobType.GENERATE_REPORT,
                "{\"generateReportParameters\": {\"startDate\": \"not-a-date\"}}");
        UUID empty = insertRaw(tenant(), JobType.UPDATE_CUSTOMERS, "{}");

        for (UUID job : List.of(wrongType, invalidValues, unreadable, empty)) {
            awaitPolledUntil(job, JobStatus.FAILED);
            assertThat(attemptCount(job)).isEqualTo(1);
            assertThat(row(job).get("error_message").toString()).contains("Invalid payload for job " + job);
        }
        assertThat(row(wrongType).get("error_message").toString()).contains("expected exactly 'generateReportParameters'");
        assertThat(row(invalidValues).get("error_message").toString())
                .contains("generateReportParameters.reportType", "generateReportParameters.dateRangeValid");
        assertThat(row(unreadable).get("error_message").toString())
                .contains("cannot be read").doesNotContain("not-a-date");
        assertThat(hook.invocations()).isEmpty();
    }

    @Test
    void executorErrorsNeverLeaveAJobRunning() {
        UUID unexpected = submit(tenant(), JobType.GENERATE_REPORT, 3);
        UUID bug = submit(tenant(), JobType.UPDATE_CUSTOMERS, 3);
        hook.script(unexpected, context -> {
            throw new RuntimeException("unclassified");
        });
        hook.script(bug, context -> {
            throw new AssertionError("programming error");
        });

        awaitPolledUntil(unexpected, JobStatus.RETRY_WAIT);
        awaitPolledUntil(bug, JobStatus.FAILED);
        assertThat(runningJobs()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_execution_lock WHERE job_id IS NOT NULL",
                Integer.class)).isZero();
    }

    @Test
    void jobWithoutRegisteredExecutorFailsPermanently() {
        String tenant = tenant();
        UUID job = submit(tenant, JobType.GENERATE_REPORT, 3);
        JobExecutionService withoutExecutors = new JobExecutionService(coordinator,
                new JobExecutorRegistry(List.of()), payloadResolver, retryService);

        ClaimedJob claimed = coordinator.tryClaim(new ClaimCandidate(job, tenant)).orElseThrow();
        withoutExecutors.execute(new ActiveExecution(claimed));

        assertThat(status(job)).isEqualTo(JobStatus.FAILED);
        assertThat(attemptCount(job)).isEqualTo(1);
        assertThat(row(job).get("error_message").toString())
                .contains("No JobExecutor is registered for job type GENERATE_REPORT");
        assertThat(slotOwner(tenant)).isNull();
    }

    @Test
    void rejectedDispatchReleasesTheClaim() {
        String tenant = tenant();
        UUID job = submit(tenant, JobType.GENERATE_REPORT);
        JobDispatcher stopped = new JobDispatcher(executionService, coordinator, heartbeats, 1, 1, 1_000);
        stopped.shutdown();

        ClaimedJob claimed = coordinator.tryClaim(new ClaimCandidate(job, tenant)).orElseThrow();
        assertThat(stopped.dispatch(claimed)).isFalse();

        assertThat(status(job)).isEqualTo(JobStatus.PENDING);
        assertThat(attemptCount(job)).isZero();
        assertThat(slotOwner(tenant)).isNull();
        assertThat(heartbeats.activeExecutions()).isEmpty();
        assertThat(hook.invocations()).isEmpty();
        awaitPolledUntil(job, JobStatus.SUCCEEDED); // and a working dispatcher picks it up normally
    }

    @Test
    void heartbeatRenewsTheLeaseOfARunningJob() throws Exception {
        String tenant = tenant();
        UUID job = submit(tenant, JobType.GENERATE_REPORT);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        hook.script(job, context -> {
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
        });
        poller.pollOnce();
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        jdbc.update("UPDATE jobs SET lease_until = now() + interval '1 second' WHERE id = ?", job);
        jdbc.update("UPDATE tenant_execution_lock SET lease_until = now() + interval '1 second' WHERE job_id = ?", job);

        heartbeats.renewAll();

        assertThat(jdbc.queryForObject("SELECT lease_until > now() + interval '30 seconds' FROM jobs WHERE id = ?",
                Boolean.class, job)).isTrue();
        assertThat(jdbc.queryForObject(
                "SELECT lease_until > now() + interval '30 seconds' FROM tenant_execution_lock WHERE job_id = ?",
                Boolean.class, job)).isTrue();
        assertThat(heartbeats.activeExecutions()).singleElement()
                .satisfies(execution -> assertThat(execution.isOwnershipLost()).isFalse());
        release.countDown();
        awaitStatus(job, JobStatus.SUCCEEDED);
    }

    // --- helpers -------------------------------------------------------------------------------

    /** Polls until attempt {@code attempt} has failed into RETRY_WAIT; returns its new next_run_at. */
    private OffsetDateTime runAttemptAndAwaitRetryWait(UUID job, int attempt) {
        await().atMost(TIMEOUT).until(() -> {
            poller.pollOnce();
            return status(job) == JobStatus.RETRY_WAIT && attemptCount(job) == attempt && slotOwner(tenantOf(job)) == null;
        });
        return jdbc.queryForObject("SELECT next_run_at FROM jobs WHERE id = ?", OffsetDateTime.class, job);
    }

    private void awaitPolledUntil(UUID job, JobStatus expected) {
        await().atMost(TIMEOUT).until(() -> {
            poller.pollOnce();
            return status(job) == expected;
        });
    }

    /** Start of the most recent attempt; call only once that attempt has finished. */
    private OffsetDateTime startedAt(UUID job) {
        return jdbc.queryForObject("SELECT started_at FROM jobs WHERE id = ?", OffsetDateTime.class, job);
    }

    private String tenantOf(UUID job) {
        return jdbc.queryForObject("SELECT tenant_id FROM jobs WHERE id = ?", String.class, job);
    }
}
