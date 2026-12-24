package com.abhi.jobengine.dispatcher;

import com.abhi.jobengine.config.JobEngineProperties;
import com.abhi.jobengine.domain.ClaimedJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Renews the leases of this instance's active executions every {@code heartbeat-interval-ms} on
 * its own thread, so neither busy workers nor a slow poll can delay a heartbeat. A renewal is a
 * conditional update on (tenant, job, worker, fencing token); when it matches nothing the job
 * was recovered by someone else, the execution is flagged as having lost ownership (see
 * {@code JobExecutionContext.isOwnershipLost()}) and renewal stops. Executions that have
 * finished are skipped, so a heartbeat cannot race the completion of its own job into a false
 * "ownership lost".
 */
@Slf4j
@Component
public class JobHeartbeatScheduler implements DisposableBean {

    private final JobExecutionCoordinator coordinator;
    private final Map<UUID, ActiveExecution> active = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler;

    public JobHeartbeatScheduler(JobExecutionCoordinator coordinator, JobEngineProperties properties) {
        this.coordinator = coordinator;
        CustomizableThreadFactory threadFactory = new CustomizableThreadFactory("job-heartbeat-");
        threadFactory.setDaemon(true);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(threadFactory);
        long interval = properties.getHeartbeatIntervalMs();
        scheduler.scheduleWithFixedDelay(this::renewAll, interval, interval, TimeUnit.MILLISECONDS);
    }

    public ActiveExecution register(ClaimedJob job) {
        ActiveExecution execution = new ActiveExecution(job);
        active.put(job.id(), execution);
        return execution;
    }

    public void unregister(ActiveExecution execution) {
        active.remove(execution.job().id(), execution);
    }

    public Collection<ActiveExecution> activeExecutions() {
        return active.values();
    }

    /** One heartbeat round. Public so tests can drive it deterministically. */
    public void renewAll() {
        for (ActiveExecution execution : active.values()) {
            if (execution.isFinished() || execution.isOwnershipLost()) {
                continue;
            }
            ClaimedJob job = execution.job();
            try {
                if (!coordinator.renewLease(job) && !execution.isFinished()) {
                    execution.markOwnershipLost();
                    log.warn("Execution ownership lost, lease could not be renewed: jobId={} tenantId={} jobType={} "
                                    + "workerId={} fencingToken={}",
                            job.id(), job.tenantId(), job.jobType(), job.workerId(), job.fencingToken());
                }
            } catch (RuntimeException ex) {
                // Keep trying on the next round; the lease may expire if the database stays unreachable.
                log.error("Lease renewal failed: jobId={} tenantId={} workerId={}",
                        job.id(), job.tenantId(), job.workerId(), ex);
            }
        }
    }

    @Override
    public void destroy() {
        scheduler.shutdownNow();
    }
}
