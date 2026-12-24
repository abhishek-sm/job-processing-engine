package com.abhi.jobengine.service;

import com.abhi.jobengine.dispatcher.ActiveExecution;
import com.abhi.jobengine.dispatcher.JobExecutionCoordinator;
import com.abhi.jobengine.dispatcher.JobPoller;
import com.abhi.jobengine.dispatcher.WorkerIdentity;
import com.abhi.jobengine.domain.ClaimedJob;
import com.abhi.jobengine.domain.JobStatus;
import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.exception.JobOwnershipLostException;
import com.abhi.jobengine.repository.ClaimCandidate;
import com.abhi.jobengine.repository.JobLifecycleRepository;
import com.abhi.jobengine.repository.TenantExecutionLockRepository;
import com.abhi.jobengine.support.EngineIntegrationTest;
import com.abhi.jobengine.support.ScriptedExecutionHook.Invocation;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Crash recovery against PostgreSQL. A "crashed" worker is one that claimed a job and then
 * stopped: its lease is pushed into the past instead of waiting for it to run out.
 */
class JobRecoveryIntegrationTests extends EngineIntegrationTest {

    @Autowired
    private JobRecoveryService recovery;

    @Autowired
    private JobPoller poller;

    @Autowired
    private TenantExecutionLockRepository tenantLocks;

    @Autowired
    private JobLifecycleRepository jobs;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private JobExecutionCoordinator worker(String id) {
        return new JobExecutionCoordinator(tenantLocks, jobs, transactionManager, new WorkerIdentity(id), 60_000);
    }

    private ClaimedJob claimAndStart(JobExecutionCoordinator worker, UUID jobId, String tenantId) {
        ClaimedJob claimed = worker.tryClaim(new ClaimCandidate(jobId, tenantId)).orElseThrow();
        assertThat(worker.markStarted(claimed)).isTrue();
        return claimed;
    }

    @Test
    void expiredLeaseIsRecoveredIntoRetryWaitAndRunsAgain() {
        String tenant = tenant();
        UUID job = submit(tenant, JobType.GENERATE_REPORT, 3);
        ClaimedJob crashed = claimAndStart(worker("crashed"), job, tenant);
        expireLease(job);

        assertThat(recovery.recoverOnce()).isEqualTo(1);

        assertThat(status(job)).isEqualTo(JobStatus.RETRY_WAIT);
        assertThat(attemptCount(job)).as("the interrupted attempt counts").isEqualTo(1);
        assertThat(scheduledDelayMs(job)).isEqualTo(RETRY_INITIAL_DELAY_MS);
        assertThat(row(job).get("locked_by")).isNull();
        assertThat(row(job).get("error_message").toString()).contains("Lease of worker crashed expired");
        assertThat(slotOwner(tenant)).isNull();
        assertThat(recovery.recoverOnce()).as("idempotent").isZero();

        makeDue(job);
        poller.pollOnce();
        awaitStatus(job, JobStatus.SUCCEEDED);
        Invocation rerun = hook.invocationsOf(job).getFirst();
        assertThat(rerun.attempt()).isEqualTo(2);
        assertThat(rerun.fencingToken()).isGreaterThan(crashed.fencingToken());
    }

    @Test
    void expiredLeaseOnTheLastAttemptFailsTheJobAndUnblocksTheTenant() {
        String tenant = tenant();
        UUID job = submit(tenant, JobType.GENERATE_REPORT, 1);
        UUID next = submit(tenant, JobType.GENERATE_REPORT);
        claimAndStart(worker("crashed"), job, tenant);
        expireLease(job);

        assertThat(recovery.recoverOnce()).isEqualTo(1);

        assertThat(status(job)).isEqualTo(JobStatus.FAILED);
        assertThat(row(job).get("completed_at")).isNotNull();
        assertThat(slotOwner(tenant)).isNull();
        poller.pollOnce();
        awaitStatus(next, JobStatus.SUCCEEDED);
    }

    @Test
    void validLeaseIsNotReclaimed() {
        String tenant = tenant();
        UUID job = submit(tenant, JobType.GENERATE_REPORT);
        ClaimedJob claimed = claimAndStart(worker("alive"), job, tenant);

        assertThat(recovery.recoverOnce()).isZero();

        assertThat(status(job)).isEqualTo(JobStatus.RUNNING);
        assertThat(slotOwner(tenant)).isEqualTo(job);
        assertThat(worker("alive").completeSucceeded(claimed)).isTrue();
    }

    @Test
    void concurrentRecoverersRecoverEachJobExactlyOnce() throws Exception {
        List<UUID> crashed = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String tenant = tenant();
            UUID job = submit(tenant, JobType.UPDATE_CUSTOMERS);
            claimAndStart(worker("crashed-" + i), job, tenant);
            expireLease(job);
            crashed.add(job);
        }
        AtomicInteger recovered = new AtomicInteger();
        List<Callable<Void>> recoverers = new ArrayList<>();
        CyclicBarrier start = new CyclicBarrier(4);
        for (int i = 0; i < 4; i++) {
            recoverers.add(() -> {
                start.await(10, TimeUnit.SECONDS);
                recovered.addAndGet(recovery.recoverOnce());
                return null;
            });
        }
        runAll(recoverers);

        assertThat(recovered).hasValue(10);
        crashed.forEach(job -> assertThat(status(job)).isEqualTo(JobStatus.RETRY_WAIT));
        crashed.forEach(job -> assertThat(attemptCount(job)).isEqualTo(1));
    }

    @Test
    void heartbeatRacingRecoveryHasExactlyOneWinner() throws Exception {
        for (int i = 0; i < 25; i++) {
            String tenant = tenant();
            UUID job = submit(tenant, JobType.GENERATE_REPORT);
            JobExecutionCoordinator worker = worker("racer");
            ClaimedJob claimed = claimAndStart(worker, job, tenant);
            expireLease(job); // expired but not yet recovered: both sides may still act
            long headStartMs = i % 4; // vary which side tends to reach the slot row first

            CyclicBarrier start = new CyclicBarrier(2);
            boolean[] renewed = new boolean[1];
            int[] recoveredCount = new int[1];
            runAll(List.of(
                    () -> { start.await(10, TimeUnit.SECONDS); Thread.sleep(headStartMs); renewed[0] = worker.renewLease(claimed); return null; },
                    () -> { start.await(10, TimeUnit.SECONDS); recoveredCount[0] = recovery.recoverOnce(); return null; }));

            if (renewed[0]) {
                assertThat(recoveredCount[0]).as("heartbeat won, recovery must back off").isZero();
                assertThat(status(job)).isEqualTo(JobStatus.RUNNING);
                assertThat(slotOwner(tenant)).isEqualTo(job);
                assertThat(worker.completeSucceeded(claimed)).isTrue();
            } else {
                assertThat(recoveredCount[0]).as("recovery won, heartbeat must fail").isEqualTo(1);
                assertThat(status(job)).isEqualTo(JobStatus.RETRY_WAIT);
                assertThat(slotOwner(tenant)).isNull();
                assertThat(worker.completeSucceeded(claimed)).isFalse();
            }
        }
    }

    @Test
    void completionRacingRecoveryHasExactlyOneWinner() throws Exception {
        for (int i = 0; i < 25; i++) {
            String tenant = tenant();
            UUID job = submit(tenant, JobType.GENERATE_REPORT);
            JobExecutionCoordinator worker = worker("racer");
            ClaimedJob claimed = claimAndStart(worker, job, tenant);
            expireLease(job);
            long headStartMs = i % 4;

            CyclicBarrier start = new CyclicBarrier(2);
            boolean[] completed = new boolean[1];
            int[] recoveredCount = new int[1];
            runAll(List.of(
                    () -> { start.await(10, TimeUnit.SECONDS); Thread.sleep(headStartMs); completed[0] = worker.completeSucceeded(claimed); return null; },
                    () -> { start.await(10, TimeUnit.SECONDS); recoveredCount[0] = recovery.recoverOnce(); return null; }));

            if (completed[0]) {
                assertThat(recoveredCount[0]).isZero();
                assertThat(status(job)).isEqualTo(JobStatus.SUCCEEDED);
            } else {
                assertThat(recoveredCount[0]).isEqualTo(1);
                assertThat(status(job)).isEqualTo(JobStatus.RETRY_WAIT);
            }
            assertThat(slotOwner(tenant)).isNull();
        }
    }

    @Test
    void heartbeatAndRecoveryInEitherOrderLeaveConsistentState() {
        // Heartbeat first: a late but successful renewal makes the lease valid again.
        String tenantA = tenant();
        UUID renewedJob = submit(tenantA, JobType.GENERATE_REPORT);
        JobExecutionCoordinator worker = worker("w1");
        ClaimedJob renewedClaim = claimAndStart(worker, renewedJob, tenantA);
        expireLease(renewedJob);
        assertThat(worker.renewLease(renewedClaim)).isTrue();
        assertThat(recovery.recoverOnce()).isZero();
        assertThat(status(renewedJob)).isEqualTo(JobStatus.RUNNING);
        assertThat(worker.completeSucceeded(renewedClaim)).isTrue();

        // Recovery first: the old claim is dead for good.
        String tenantB = tenant();
        UUID recoveredJob = submit(tenantB, JobType.GENERATE_REPORT);
        ClaimedJob lostClaim = claimAndStart(worker, recoveredJob, tenantB);
        expireLease(recoveredJob);
        assertThat(recovery.recoverOnce()).isEqualTo(1);
        assertThat(worker.renewLease(lostClaim)).isFalse();
        assertThat(worker.completeSucceeded(lostClaim)).isFalse();
        assertThat(status(recoveredJob)).isEqualTo(JobStatus.RETRY_WAIT);
        assertThat(slotOwner(tenantB)).isNull();
    }

    @Test
    void heartbeatFlagsExecutionWhoseJobWasRecovered() {
        String tenant = tenant();
        UUID job = submit(tenant, JobType.GENERATE_REPORT);
        ClaimedJob claimed = claimAndStart(worker("paused"), job, tenant);
        ActiveExecution execution = heartbeats.register(claimed);
        try {
            expireLease(job);
            recovery.recoverOnce();

            heartbeats.renewAll();

            assertThat(execution.isOwnershipLost()).isTrue();
            assertThat(execution.context().isOwnershipLost()).isTrue();
            assertThatThrownBy(() -> execution.context().ensureOwnership())
                    .isInstanceOf(JobOwnershipLostException.class);
            assertThat(status(job)).isEqualTo(JobStatus.RETRY_WAIT);
        } finally {
            heartbeats.unregister(execution);
        }
    }

    @Test
    void runningJobWithoutSlotOrLeaseIsRecovered() {
        String tenant = tenant();
        UUID orphan = submit(tenant, JobType.GENERATE_REPORT);
        // E.g. left behind by a version without slots: RUNNING, no lease, no slot row.
        jdbc.update("UPDATE jobs SET job_status = 'RUNNING', attempt_count = 1, locked_by = 'ghost' WHERE id = ?", orphan);

        assertThat(recovery.recoverOnce()).isEqualTo(1);

        assertThat(status(orphan)).isEqualTo(JobStatus.RETRY_WAIT);
        assertThat(row(orphan).get("error_message").toString()).contains("Worker ghost no longer holds the tenant slot");
    }

    @Test
    void expiredSlotPointingAtAFinishedJobIsFreed() {
        String tenant = tenant();
        UUID done = submit(tenant, JobType.GENERATE_REPORT);
        UUID next = submit(tenant, JobType.GENERATE_REPORT);
        jdbc.update("UPDATE jobs SET job_status = 'SUCCEEDED' WHERE id = ?", done);
        jdbc.update("""
                INSERT INTO tenant_execution_lock (tenant_id, job_id, locked_by, lease_until, acquired_at, fencing_token)
                VALUES (?, ?, 'ghost', now() - interval '1 minute', now() - interval '2 minutes', 7)""", tenant, done);

        assertThat(recovery.recoverOnce()).as("no attempt to end").isZero();

        assertThat(slotOwner(tenant)).isNull();
        assertThat(status(done)).isEqualTo(JobStatus.SUCCEEDED);
        poller.pollOnce();
        awaitStatus(next, JobStatus.SUCCEEDED);
        assertThat(hook.invocationsOf(next).getFirst().fencingToken()).isEqualTo(8);
    }

    private static void runAll(List<Callable<Void>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            List<Future<Void>> futures = new ArrayList<>();
            tasks.forEach(task -> futures.add(pool.submit(task)));
            for (Future<Void> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
