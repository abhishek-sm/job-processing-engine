package com.abhi.jobengine.support;

import com.abhi.jobengine.domain.JobStatus;
import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.dto.CreateJobRequest;
import com.abhi.jobengine.dispatcher.JobDispatcher;
import com.abhi.jobengine.dispatcher.JobHeartbeatScheduler;
import com.abhi.jobengine.executor.PlaceholderExecutionHook;
import com.abhi.jobengine.service.JobService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;

/**
 * Base for engine tests against a real PostgreSQL (Testcontainers). The engine's own schedules
 * are off ({@code job-engine.enabled=false} from the test config), so tests drive polling,
 * heartbeats and recovery explicitly and deterministically. Every test starts from empty
 * {@code jobs} and {@code tenant_execution_lock} tables. All subclasses share one cached
 * application context, so they must not change its properties.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "job-engine.worker-pool-size=" + EngineIntegrationTest.WORKER_POOL_SIZE,
        "job-engine.queue-capacity=" + EngineIntegrationTest.WORKER_POOL_SIZE,
        "job-engine.retry.initial-delay-ms=" + EngineIntegrationTest.RETRY_INITIAL_DELAY_MS,
        "job-engine.retry.multiplier=2.0",
        "job-engine.retry.max-delay-ms=" + EngineIntegrationTest.RETRY_MAX_DELAY_MS,
        "job-engine.retry.jitter-factor=0",
        "job-engine.shutdown-timeout-ms=5000",
        "spring.jpa.show-sql=false"})
@Import(EngineIntegrationTest.HookConfig.class)
public abstract class EngineIntegrationTest {

    public static final int WORKER_POOL_SIZE = 2;
    public static final long RETRY_INITIAL_DELAY_MS = 300;
    public static final long RETRY_MAX_DELAY_MS = 1_000;
    protected static final Duration TIMEOUT = Duration.ofSeconds(20);

    protected final ScriptedExecutionHook hook = ScriptedExecutionHook.SHARED;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected JobService jobService;

    @Autowired
    protected JobDispatcher dispatcher;

    @Autowired
    protected JobHeartbeatScheduler heartbeats;

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", PostgresTestContainer::jdbcUrl);
        registry.add("spring.datasource.username", PostgresTestContainer::username);
        registry.add("spring.datasource.password", PostgresTestContainer::password);
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class HookConfig {
        @Bean
        PlaceholderExecutionHook scriptedExecutionHook() {
            return ScriptedExecutionHook.SHARED;
        }
    }

    @BeforeEach
    void resetDatabaseAndHook() {
        hook.reset();
        jdbc.execute("TRUNCATE jobs, tenant_execution_lock");
    }

    @AfterEach
    void awaitWorkersIdle() {
        // A test must not leave work running into the next one.
        await().atMost(TIMEOUT).until(() -> heartbeats.activeExecutions().isEmpty()
                && dispatcher.availableCapacity() == WORKER_POOL_SIZE);
    }

    // --- job creation --------------------------------------------------------------------------

    /** Submits a valid job through the real service, like the REST API does. */
    protected UUID submit(String tenantId, JobType jobType) {
        return submit(tenantId, jobType, 3);
    }

    protected UUID submit(String tenantId, JobType jobType, int maxAttempts) {
        return jobService.createJob(CreateJobRequest.builder()
                .tenantId(tenantId)
                .jobType(jobType)
                .payload(TestPayloads.valid(jobType))
                .maxAttempts(maxAttempts)
                .build()).getId();
    }

    /** Inserts a job with an arbitrary stored payload, bypassing API validation. */
    protected UUID insertRaw(String tenantId, JobType jobType, String payloadJson) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO jobs (id, tenant_id, job_type, payload) VALUES (?, ?, ?, ?::jsonb)",
                id, tenantId, jobType.name(), payloadJson);
        return id;
    }

    // --- database state ------------------------------------------------------------------------

    protected JobStatus status(UUID jobId) {
        return JobStatus.valueOf(jdbc.queryForObject("SELECT job_status FROM jobs WHERE id = ?", String.class, jobId));
    }

    protected Map<String, Object> row(UUID jobId) {
        return jdbc.queryForMap("SELECT * FROM jobs WHERE id = ?", jobId);
    }

    protected int attemptCount(UUID jobId) {
        return jdbc.queryForObject("SELECT attempt_count FROM jobs WHERE id = ?", Integer.class, jobId);
    }

    /** {@code next_run_at - updated_at} in ms: the retry delay applied by the last transition. */
    protected long scheduledDelayMs(UUID jobId) {
        return jdbc.queryForObject(
                "SELECT round(extract(epoch FROM next_run_at - updated_at) * 1000) FROM jobs WHERE id = ?",
                Long.class, jobId);
    }

    protected UUID slotOwner(String tenantId) {
        List<UUID> owners = jdbc.queryForList(
                "SELECT job_id FROM tenant_execution_lock WHERE tenant_id = ?", UUID.class, tenantId);
        return owners.isEmpty() ? null : owners.getFirst();
    }

    protected int runningJobs() {
        return jdbc.queryForObject("SELECT count(*) FROM jobs WHERE job_status = 'RUNNING'", Integer.class);
    }

    /** Makes a waiting job due now (instead of sleeping through its backoff). */
    protected void makeDue(UUID jobId) {
        jdbc.update("UPDATE jobs SET next_run_at = now() WHERE id = ?", jobId);
    }

    /** Simulates a worker that stopped heartbeating: its lease is in the past on job and slot. */
    protected void expireLease(UUID jobId) {
        jdbc.update("UPDATE jobs SET lease_until = now() - interval '1 second' WHERE id = ?", jobId);
        jdbc.update("UPDATE tenant_execution_lock SET lease_until = now() - interval '1 second' WHERE job_id = ?",
                jobId);
    }

    protected void awaitStatus(UUID jobId, JobStatus expected) {
        await().atMost(TIMEOUT).until(() -> status(jobId) == expected);
    }

    protected static String tenant() {
        return "tenant-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
