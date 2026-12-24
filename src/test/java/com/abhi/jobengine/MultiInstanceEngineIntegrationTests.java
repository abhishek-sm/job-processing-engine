package com.abhi.jobengine;

import com.abhi.jobengine.dispatcher.JobEngineLifecycle;
import com.abhi.jobengine.dispatcher.JobHeartbeatScheduler;
import com.abhi.jobengine.domain.JobStatus;
import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.dto.CreateJobRequest;
import com.abhi.jobengine.service.JobService;
import com.abhi.jobengine.support.EngineIntegrationTest;
import com.abhi.jobengine.support.PostgresTestContainer;
import com.abhi.jobengine.support.ScriptedExecutionHook;
import com.abhi.jobengine.support.TestPayloads;
import com.abhi.jobengine.support.ScriptedExecutionHook.Invocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Two complete, enabled application instances (separate Spring contexts: own scheduler, worker
 * pool, heartbeat thread and connection pool) sharing one PostgreSQL database, as two deployed
 * nodes would. Nothing is shared between them except the database and the test's recording hook.
 */
class MultiInstanceEngineIntegrationTests {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    private final ScriptedExecutionHook hook = ScriptedExecutionHook.SHARED;
    private final List<ConfigurableApplicationContext> instances = new ArrayList<>();

    @BeforeEach
    void reset() {
        hook.reset();
    }

    @AfterEach
    void closeInstances() {
        instances.forEach(ConfigurableApplicationContext::close);
        hook.reset();
    }

    private ConfigurableApplicationContext startInstance(String workerId) {
        ConfigurableApplicationContext context = new SpringApplicationBuilder(
                JobProcessingEngineApplication.class, EngineIntegrationTest.HookConfig.class)
                .web(WebApplicationType.NONE)
                // Command-line arguments: they override the test-classpath config (enabled=false).
                .run("--spring.datasource.url=" + PostgresTestContainer.jdbcUrl(),
                        "--spring.datasource.username=" + PostgresTestContainer.username(),
                        "--spring.datasource.password=" + PostgresTestContainer.password(),
                        "--spring.datasource.hikari.maximum-pool-size=6",
                        "--job-engine.enabled=true",
                        "--job-engine.worker-id=" + workerId,
                        "--job-engine.initial-delay-ms=0",
                        "--job-engine.polling-interval-ms=50",
                        "--job-engine.worker-pool-size=3",
                        "--job-engine.queue-capacity=3",
                        "--job-engine.heartbeat-interval-ms=200",
                        "--job-engine.lease-duration-ms=1000",
                        "--job-engine.recovery-interval-ms=200",
                        "--job-engine.retry.initial-delay-ms=100",
                        "--job-engine.retry.jitter-factor=0",
                        "--job-engine.shutdown-timeout-ms=10000");
        instances.add(context);
        return context;
    }

    @Test
    void instancesShareTheWorkWithoutDoubleClaimsAndKeepEveryTenantSerialAndFifo() {
        ConfigurableApplicationContext a = startInstance("instance-a");
        JdbcTemplate jdbc = a.getBean(JdbcTemplate.class);
        jdbc.execute("TRUNCATE jobs, tenant_execution_lock");
        // Pause every job briefly so the instances genuinely compete and overlap.
        hook.scriptDefault(context -> Thread.sleep(15));
        startInstance("instance-b");

        JobService jobService = a.getBean(JobService.class);
        Map<String, List<UUID>> submitted = new LinkedHashMap<>();
        for (int t = 0; t < 6; t++) {
            String tenant = "tenant-" + t + "-" + UUID.randomUUID().toString().substring(0, 6);
            List<UUID> ids = new ArrayList<>();
            for (int j = 0; j < 6; j++) {
                ids.add(submit(jobService, tenant, JobType.values()[(t + j) % JobType.values().length]));
            }
            submitted.put(tenant, ids);
        }

        await().atMost(TIMEOUT).until(() ->
                jdbc.queryForObject("SELECT count(*) FROM jobs WHERE job_status = 'SUCCEEDED'", Integer.class) == 36);

        List<Invocation> invocations = hook.invocations();
        assertThat(invocations).as("each job executed exactly once (no failures were injected)")
                .extracting(Invocation::jobId).doesNotHaveDuplicates().hasSize(36);
        assertThat(hook.tenantOverlapObserved()).as("two jobs of one tenant ran at the same time").isFalse();
        submitted.forEach((tenant, ids) -> assertThat(hook.executionOrder(tenant)).as(tenant).isEqualTo(ids));
        assertThat(hook.maxConcurrentExecutions()).as("different tenants ran in parallel").isGreaterThan(1);
        Map<String, Long> perInstance = invocations.stream()
                .collect(Collectors.groupingBy(Invocation::workerId, Collectors.counting()));
        assertThat(perInstance).as("both instances executed jobs").containsOnlyKeys("instance-a", "instance-b");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_execution_lock WHERE job_id IS NOT NULL",
                Integer.class)).isZero();
    }

    @Test
    void jobOfAHungInstanceIsRecoveredByAnotherAndTheStaleCompletionIsRejected() throws Exception {
        ConfigurableApplicationContext a = startInstance("instance-a");
        JdbcTemplate jdbc = a.getBean(JdbcTemplate.class);
        jdbc.execute("TRUNCATE jobs, tenant_execution_lock");
        String tenant = "tenant-" + UUID.randomUUID().toString().substring(0, 8);

        CountDownLatch aRunning = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        hook.scriptDefault(context -> {
            if (context.workerId().equals("instance-a")) {
                aRunning.countDown();
                releaseA.await(30, TimeUnit.SECONDS); // a long GC pause / partition
            }
        });
        JobService jobService = a.getBean(JobService.class);
        UUID first = submit(jobService, tenant, JobType.GENERATE_REPORT);
        UUID second = submit(jobService, tenant, JobType.UPDATE_CUSTOMERS);
        assertThat(aRunning.await(20, TimeUnit.SECONDS)).isTrue();

        // Instance A hangs: no more polling, recovery or heartbeats; its worker is stuck in the job.
        CompletableFuture<Void> aShutdown = CompletableFuture.runAsync(() -> a.getBean(JobEngineLifecycle.class).stop());
        a.getBean(JobHeartbeatScheduler.class).destroy();
        long staleToken = jdbc.queryForObject("SELECT fencing_token FROM jobs WHERE id = ?", Long.class, first);

        startInstance("instance-b");
        await().atMost(TIMEOUT).until(() -> status(jdbc, first) == JobStatus.SUCCEEDED
                && status(jdbc, second) == JobStatus.SUCCEEDED);

        Map<String, Object> recovered = jdbc.queryForMap("SELECT * FROM jobs WHERE id = ?", first);
        assertThat(recovered.get("attempt_count")).isEqualTo(2);
        assertThat((Long) recovered.get("fencing_token")).isGreaterThan(staleToken);
        assertThat(hook.invocationsOf(first)).extracting(Invocation::workerId)
                .as("at-least-once: the hung attempt and the recovered one")
                .containsExactly("instance-a", "instance-b");
        assertThat(hook.invocationsOf(second)).extracting(Invocation::workerId).containsExactly("instance-b");
        assertThat(jdbc.queryForObject("SELECT started_at FROM jobs WHERE id = ?", OffsetDateTime.class, second))
                .as("the next job of the tenant started only after the recovered one finished")
                .isAfterOrEqualTo(jdbc.queryForObject("SELECT completed_at FROM jobs WHERE id = ?",
                        OffsetDateTime.class, first));

        // A wakes up and reports success for its old attempt: rejected by the fencing checks.
        OffsetDateTime completedByB = updatedAt(jdbc, first);
        releaseA.countDown();
        aShutdown.get(20, TimeUnit.SECONDS);
        Map<String, Object> afterStaleWrite = jdbc.queryForMap("SELECT * FROM jobs WHERE id = ?", first);
        assertThat(afterStaleWrite.get("job_status")).isEqualTo("SUCCEEDED");
        assertThat(updatedAt(jdbc, first)).as("no write after B completed it").isEqualTo(completedByB);
        assertThat(afterStaleWrite.get("locked_by")).isNull();
    }

    private static UUID submit(JobService jobService, String tenant, JobType jobType) {
        return jobService.createJob(CreateJobRequest.builder()
                .tenantId(tenant)
                .jobType(jobType)
                .payload(TestPayloads.valid(jobType))
                .build()).getId();
    }

    private static OffsetDateTime updatedAt(JdbcTemplate jdbc, UUID id) {
        return jdbc.queryForObject("SELECT updated_at FROM jobs WHERE id = ?", OffsetDateTime.class, id);
    }

    private static JobStatus status(JdbcTemplate jdbc, UUID id) {
        return JobStatus.valueOf(jdbc.queryForObject("SELECT job_status FROM jobs WHERE id = ?", String.class, id));
    }
}
