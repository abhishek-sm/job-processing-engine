package com.abhi.jobengine.dispatcher;

import com.abhi.jobengine.config.JobEngineProperties;
import com.abhi.jobengine.domain.ClaimedJob;
import com.abhi.jobengine.service.JobExecutionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Hands claimed jobs to a fixed-size worker pool.
 *
 * <p>Backpressure works in two layers. Capacity is reserved before a claim: the poller calls
 * {@link #tryReserve()} once per job and claims nothing once the {@code worker-pool-size} slots
 * are taken, so excess jobs stay unclaimed in the database for this or another instance. The
 * pool itself is bounded ({@code queue-capacity}) and uses {@link ThreadPoolExecutor.AbortPolicy}:
 * a rejected job (in practice only during shutdown) has its claim released in the database,
 * never runs on the calling (polling) thread, and is never dropped while marked RUNNING.
 */
@Slf4j
@Component
public class JobDispatcher implements DisposableBean {

    private final ThreadPoolExecutor workers;
    private final Semaphore capacity;
    private final JobExecutionService executionService;
    private final JobExecutionCoordinator coordinator;
    private final JobHeartbeatScheduler heartbeats;
    private final long shutdownTimeoutMs;

    @Autowired
    public JobDispatcher(JobExecutionService executionService, JobExecutionCoordinator coordinator,
                         JobHeartbeatScheduler heartbeats, JobEngineProperties properties) {
        this(executionService, coordinator, heartbeats, properties.getWorkerPoolSize(),
                properties.getQueueCapacity(), properties.getShutdownTimeoutMs());
    }

    JobDispatcher(JobExecutionService executionService, JobExecutionCoordinator coordinator,
                  JobHeartbeatScheduler heartbeats, int workerPoolSize, int queueCapacity, long shutdownTimeoutMs) {
        this.executionService = executionService;
        this.coordinator = coordinator;
        this.heartbeats = heartbeats;
        this.shutdownTimeoutMs = shutdownTimeoutMs;
        this.capacity = new Semaphore(workerPoolSize);
        this.workers = new ThreadPoolExecutor(workerPoolSize, workerPoolSize, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity), new CustomizableThreadFactory("job-worker-"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    /** Free worker slots, i.e. how many jobs the poller may claim right now. */
    public int availableCapacity() {
        return capacity.availablePermits();
    }

    /** Reserves a worker slot for one claim; false if all workers are busy. */
    public boolean tryReserve() {
        return !workers.isShutdown() && capacity.tryAcquire();
    }

    /** Returns a reservation that was not used because the claim did not succeed. */
    public void cancelReservation() {
        capacity.release();
    }

    /**
     * Starts executing a committed claim on a worker thread, consuming one reservation. If the
     * pool rejects it, the claim is released in the database and false is returned.
     */
    public boolean dispatch(ClaimedJob job) {
        ActiveExecution execution = heartbeats.register(job);
        try {
            workers.execute(new DispatchedJob(execution));
            return true;
        } catch (RejectedExecutionException ex) {
            heartbeats.unregister(execution);
            capacity.release();
            log.warn("Job rejected due to worker capacity, releasing claim: jobId={} tenantId={} jobType={} workerId={}",
                    job.id(), job.tenantId(), job.jobType(), job.workerId());
            releaseClaim(job);
            return false;
        }
    }

    /** Executions currently running or waiting for a worker thread. */
    public int inFlight() {
        return workers.getActiveCount() + workers.getQueue().size();
    }

    /**
     * Stops accepting jobs and waits up to {@code shutdown-timeout-ms} for running ones. Queued jobs
     * that never started have their claims released; jobs still running after the timeout are
     * interrupted and, if they cannot record an outcome, are recovered once their lease expires.
     */
    public void shutdown() {
        if (workers.isShutdown()) {
            return;
        }
        workers.shutdown();
        try {
            if (!workers.awaitTermination(shutdownTimeoutMs, TimeUnit.MILLISECONDS)) {
                List<Runnable> neverStarted = workers.shutdownNow();
                log.warn("Worker pool did not finish within {} ms; interrupted running jobs, releasing {} queued claims",
                        shutdownTimeoutMs, neverStarted.size());
                for (Runnable runnable : neverStarted) {
                    if (runnable instanceof DispatchedJob dispatched) {
                        heartbeats.unregister(dispatched.execution);
                        releaseClaim(dispatched.execution.job());
                    }
                }
            }
        } catch (InterruptedException ex) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void destroy() {
        shutdown();
    }

    private void releaseClaim(ClaimedJob job) {
        try {
            if (!coordinator.releaseClaim(job)) {
                log.warn("Execution ownership lost before the claim could be released: {}", job);
            }
        } catch (RuntimeException ex) {
            log.error("Could not release claim; recovery will reclaim it when the lease expires: {}", job, ex);
        }
    }

    /** Worker-pool task; keeps a reference to its execution so unstarted claims can be released. */
    private final class DispatchedJob implements Runnable {

        private final ActiveExecution execution;

        private DispatchedJob(ActiveExecution execution) {
            this.execution = execution;
        }

        @Override
        public void run() {
            try {
                executionService.execute(execution);
            } finally {
                heartbeats.unregister(execution);
                capacity.release();
            }
        }
    }
}
