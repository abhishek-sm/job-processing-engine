package com.abhi.jobengine.dispatcher;

import com.abhi.jobengine.domain.ClaimedJob;
import com.abhi.jobengine.domain.JobStatus;
import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.domain.TenantExecutionLock;
import com.abhi.jobengine.repository.ClaimCandidate;
import com.abhi.jobengine.repository.JobLifecycleRepository;
import com.abhi.jobengine.repository.TenantExecutionLockRepository;
import com.abhi.jobengine.service.JobRecoveryService;
import com.abhi.jobengine.support.EngineIntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Claim semantics of {@link JobExecutionCoordinator} against PostgreSQL: tenant FIFO, the
 * single execution slot per tenant, fencing, and contention between several workers. Separate
 * coordinator instances with distinct {@link WorkerIdentity}s stand in for application
 * instances; they share nothing but the database.
 */
class JobClaimingIntegrationTests extends EngineIntegrationTest {

    @Autowired
    private TenantExecutionLockRepository tenantLocks;

    @Autowired
    private JobLifecycleRepository jobs;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JobRecoveryService recovery;

    private JobExecutionCoordinator worker(String id) {
        return new JobExecutionCoordinator(tenantLocks, jobs, transactionManager, new WorkerIdentity(id), 60_000);
    }

    private Optional<ClaimedJob> claim(JobExecutionCoordinator worker, UUID jobId, String tenantId) {
        return worker.tryClaim(new ClaimCandidate(jobId, tenantId));
    }

    @Test
    void offersAndClaimsOnlyTheTenantsFifoHead() {
        String tenant = tenant();
        UUID first = submit(tenant, JobType.GENERATE_REPORT);
        UUID second = submit(tenant, JobType.UPDATE_CUSTOMERS);
        JobExecutionCoordinator worker = worker("w1");

        assertThat(jobs.findClaimCandidates(10)).containsExactly(new ClaimCandidate(first, tenant));
        // A stale candidate list cannot make the second job jump the queue.
        assertThat(claim(worker, second, tenant)).isEmpty();

        ClaimedJob claimed = claim(worker, first, tenant).orElseThrow();
        assertThat(claimed.attempt()).isEqualTo(1);
        assertThat(claimed.fencingToken()).isEqualTo(1);
        assertThat(status(first)).isEqualTo(JobStatus.RUNNING);
        assertThat(row(first)).containsEntry("locked_by", "w1").containsEntry("fencing_token", 1L);
        assertThat(row(first).get("started_at")).as("set when a worker starts, not at claim").isNull();
        assertThat(slotOwner(tenant)).isEqualTo(first);

        // While the head runs, nothing else of the tenant is offered or claimable.
        assertThat(jobs.findClaimCandidates(10)).isEmpty();
        assertThat(claim(worker("w2"), second, tenant)).isEmpty();
        assertThat(status(second)).isEqualTo(JobStatus.PENDING);
    }

    @Test
    void laterJobCannotBypassEarlierJobWaitingForRetry() {
        String tenant = tenant();
        UUID first = submit(tenant, JobType.GENERATE_REPORT);
        UUID second = submit(tenant, JobType.GENERATE_REPORT);
        JobExecutionCoordinator worker = worker("w1");

        ClaimedJob claimed = claim(worker, first, tenant).orElseThrow();
        assertThat(worker.completeForRetry(claimed, 60_000, "transient")).isTrue();
        assertThat(status(first)).isEqualTo(JobStatus.RETRY_WAIT);
        assertThat(slotOwner(tenant)).as("slot is free while the head waits").isNull();

        assertThat(jobs.findClaimCandidates(10)).isEmpty();
        assertThat(claim(worker, second, tenant)).isEmpty();
        assertThat(status(second)).isEqualTo(JobStatus.PENDING);

        makeDue(first);
        assertThat(jobs.findClaimCandidates(10)).containsExactly(new ClaimCandidate(first, tenant));
        ClaimedJob retry = claim(worker, first, tenant).orElseThrow();
        assertThat(retry.attempt()).isEqualTo(2);
        assertThat(retry.fencingToken()).isGreaterThan(claimed.fencingToken());
        assertThat(retry.claimedFrom()).isEqualTo(JobStatus.RETRY_WAIT);
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"SUCCEEDED", "FAILED", "CANCELLED"})
    void finishedHeadUnblocksTheNextJob(JobStatus terminal) {
        String tenant = tenant();
        UUID first = submit(tenant, JobType.GENERATE_REPORT);
        UUID second = submit(tenant, JobType.GENERATE_REPORT);
        jdbc.update("UPDATE jobs SET job_status = ? WHERE id = ?", terminal.name(), first);

        assertThat(jobs.findClaimCandidates(10)).containsExactly(new ClaimCandidate(second, tenant));
        assertThat(claim(worker("w1"), second, tenant)).isPresent();
    }

    @Test
    void successfulCompletionRecordsTheOutcomeAndFreesTheSlot() {
        String tenant = tenant();
        UUID first = submit(tenant, JobType.GENERATE_REPORT);
        UUID second = submit(tenant, JobType.GENERATE_REPORT);
        JobExecutionCoordinator worker = worker("w1");

        ClaimedJob claimed = claim(worker, first, tenant).orElseThrow();
        assertThat(worker.markStarted(claimed)).isTrue();
        assertThat(worker.completeSucceeded(claimed)).isTrue();

        Map<String, Object> done = row(first);
        assertThat(done.get("job_status")).isEqualTo("SUCCEEDED");
        assertThat(done.get("attempt_count")).isEqualTo(1);
        assertThat(done.get("started_at")).isNotNull();
        assertThat(done.get("completed_at")).isNotNull();
        assertThat(done.get("locked_by")).isNull();
        assertThat(done.get("lease_until")).isNull();
        assertThat(slotOwner(tenant)).isNull();
        assertThat(claim(worker, second, tenant)).isPresent();
    }

    @Test
    void releasedClaimReturnsTheJobUntouched() {
        String tenant = tenant();
        UUID job = submit(tenant, JobType.GENERATE_REPORT);
        JobExecutionCoordinator worker = worker("w1");

        ClaimedJob claimed = claim(worker, job, tenant).orElseThrow();
        assertThat(worker.releaseClaim(claimed)).isTrue();

        assertThat(status(job)).isEqualTo(JobStatus.PENDING);
        assertThat(attemptCount(job)).as("an attempt that never started is not counted").isZero();
        assertThat(row(job).get("locked_by")).isNull();
        assertThat(slotOwner(tenant)).isNull();
        assertThat(claim(worker, job, tenant).orElseThrow().fencingToken())
                .as("fencing tokens never go backwards").isEqualTo(claimed.fencingToken() + 1);
    }

    @Test
    void headWithNoAttemptsLeftIsFailedInsteadOfBlockingTheTenant() {
        String tenant = tenant();
        UUID first = submit(tenant, JobType.GENERATE_REPORT, 2);
        UUID second = submit(tenant, JobType.GENERATE_REPORT);
        // As if its limit had been lowered while it waited for a retry.
        jdbc.update("UPDATE jobs SET job_status = 'RETRY_WAIT', attempt_count = 2 WHERE id = ?", first);

        assertThat(claim(worker("w1"), first, tenant)).isEmpty();

        assertThat(status(first)).isEqualTo(JobStatus.FAILED);
        assertThat(row(first).get("error_message").toString()).contains("No attempts left");
        assertThat(claim(worker("w1"), second, tenant)).isPresent();
    }

    @Test
    void staleWorkerCannotTouchAJobRecoveredAndReclaimedByAnotherWorker() {
        String tenant = tenant();
        UUID job = submit(tenant, JobType.GENERATE_REPORT);
        JobExecutionCoordinator stale = worker("stale");
        JobExecutionCoordinator fresh = worker("fresh");

        ClaimedJob old = claim(stale, job, tenant).orElseThrow();
        assertThat(stale.markStarted(old)).isTrue();
        expireLease(job); // "stale" pauses past its lease...
        assertThat(recovery.recoverOnce()).isEqualTo(1);
        makeDue(job);
        ClaimedJob current = claim(fresh, job, tenant).orElseThrow(); // ...and "fresh" takes over.

        // "stale" resumes: every write it attempts is rejected.
        assertThat(stale.renewLease(old)).isFalse();
        assertThat(stale.markStarted(old)).isFalse();
        assertThat(stale.completeSucceeded(old)).isFalse();
        assertThat(stale.completeFailed(old, "late failure")).isFalse();
        assertThat(stale.completeForRetry(old, 0, "late retry")).isFalse();
        assertThat(stale.releaseClaim(old)).isFalse();

        assertThat(status(job)).isEqualTo(JobStatus.RUNNING);
        assertThat(row(job)).containsEntry("locked_by", "fresh")
                .containsEntry("fencing_token", current.fencingToken());
        TenantExecutionLock slot = tenantLocks.find(tenant).orElseThrow();
        assertThat(slot.jobId()).isEqualTo(job);
        assertThat(slot.lockedBy()).isEqualTo("fresh");
        assertThat(fresh.completeSucceeded(current)).isTrue();
    }

    @Test
    void concurrentWorkersNeverClaimTheSameJobOrTwoJobsOfOneTenant() throws Exception {
        int tenants = 30;
        Map<String, UUID> heads = new LinkedHashMap<>();
        for (int t = 0; t < tenants; t++) {
            String tenant = tenant();
            heads.put(tenant, submit(tenant, JobType.GENERATE_REPORT));
            submit(tenant, JobType.GENERATE_REPORT);
            submit(tenant, JobType.GENERATE_REPORT);
        }
        int workers = 8;
        CyclicBarrier start = new CyclicBarrier(workers);
        List<ClaimedJob> claims = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int w = 0; w < workers; w++) {
                JobExecutionCoordinator worker = worker("w" + w);
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    // Everyone races over the same candidates, several times.
                    for (int round = 0; round < 3; round++) {
                        for (UUID id : heads.values()) {
                            String tenant = jdbc.queryForObject("SELECT tenant_id FROM jobs WHERE id = ?", String.class, id);
                            claim(worker, id, tenant).ifPresent(claims::add);
                        }
                        jobs.findClaimCandidates(100).forEach(c -> claim(worker, c.jobId(), c.tenantId()).ifPresent(claims::add));
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(claims).extracting(ClaimedJob::id).doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(heads.values());
        assertThat(runningJobs()).isEqualTo(tenants);
        heads.forEach((tenant, head) -> assertThat(slotOwner(tenant)).isEqualTo(head));
    }

    @Test
    void concurrentWorkersRunEachTenantStrictlyInSubmissionOrder() throws Exception {
        int tenants = 6;
        int jobsPerTenant = 8;
        Map<String, List<UUID>> submitted = new LinkedHashMap<>();
        JobType[] types = JobType.values();
        for (int t = 0; t < tenants; t++) {
            String tenant = tenant();
            List<UUID> ids = new ArrayList<>();
            for (int j = 0; j < jobsPerTenant; j++) {
                ids.add(submit(tenant, types[j % types.length]));
            }
            submitted.put(tenant, ids);
        }
        int total = tenants * jobsPerTenant;

        Map<String, List<UUID>> executed = new ConcurrentHashMap<>();
        Map<String, AtomicInteger> runningPerTenant = new ConcurrentHashMap<>();
        AtomicInteger overlaps = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger maxGlobal = new AtomicInteger();
        AtomicInteger global = new AtomicInteger();

        int workers = 6;
        CyclicBarrier start = new CyclicBarrier(workers);
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int w = 0; w < workers; w++) {
                JobExecutionCoordinator worker = worker("w" + w);
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    while (completed.get() < total) {
                        for (ClaimCandidate candidate : jobs.findClaimCandidates(tenants)) {
                            Optional<ClaimedJob> claimed = claim(worker, candidate.jobId(), candidate.tenantId());
                            if (claimed.isEmpty()) {
                                continue;
                            }
                            ClaimedJob job = claimed.get();
                            AtomicInteger tenantRunning = runningPerTenant.computeIfAbsent(job.tenantId(), x -> new AtomicInteger());
                            if (tenantRunning.incrementAndGet() > 1) {
                                overlaps.incrementAndGet();
                            }
                            maxGlobal.accumulateAndGet(global.incrementAndGet(), Math::max);
                            executed.computeIfAbsent(job.tenantId(), x -> Collections.synchronizedList(new ArrayList<>()))
                                    .add(job.id());
                            Thread.sleep(2); // "work", so executions of different tenants overlap
                            global.decrementAndGet();
                            tenantRunning.decrementAndGet(); // before the slot is released below
                            assertThat(worker.completeSucceeded(job)).isTrue();
                            completed.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(120, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(overlaps).as("two jobs of one tenant held the slot at once").hasValue(0);
        assertThat(executed).isEqualTo(submitted);
        assertThat(maxGlobal.get()).as("different tenants ran concurrently").isGreaterThan(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM jobs WHERE job_status = 'SUCCEEDED'", Integer.class))
                .isEqualTo(total);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_execution_lock WHERE job_id IS NOT NULL",
                Integer.class)).isZero();
        assertThat(Set.copyOf(jdbc.queryForList("SELECT DISTINCT attempt_count FROM jobs", Integer.class)))
                .containsExactly(1);
    }
}
