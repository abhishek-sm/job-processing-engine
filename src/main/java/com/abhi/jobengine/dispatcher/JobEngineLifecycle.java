package com.abhi.jobengine.dispatcher;

import com.abhi.jobengine.config.JobEngineProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Switches the engine on and off with the Spring lifecycle. It starts after every singleton,
 * including Flyway, is initialised (so nothing is claimed during migration or startup), and
 * only when {@code job-engine.enabled=true}. On shutdown it stops before the web server and the
 * datasource: polling and recovery stop at once, then running jobs get
 * {@code shutdown-timeout-ms} to finish.
 */
@Slf4j
@Component
public class JobEngineLifecycle implements SmartLifecycle {

    private final JobEngineProperties properties;
    private final JobDispatcher dispatcher;
    private final WorkerIdentity worker;
    private volatile boolean running;

    public JobEngineLifecycle(JobEngineProperties properties, JobDispatcher dispatcher, WorkerIdentity worker) {
        this.properties = properties;
        this.dispatcher = dispatcher;
        this.worker = worker;
        if (!properties.isEnabled()) {
            log.info("Job engine disabled (job-engine.enabled=false); jobs will not be polled or recovered");
        }
    }

    @Override
    public void start() {
        running = true;
        log.info("Job engine started: workerId={} workerPoolSize={} pollingIntervalMs={} leaseDurationMs={} "
                        + "heartbeatIntervalMs={} recoveryIntervalMs={}",
                worker.id(), properties.getWorkerPoolSize(), properties.getPollingIntervalMs(),
                properties.getLeaseDurationMs(), properties.getHeartbeatIntervalMs(), properties.getRecoveryIntervalMs());
    }

    @Override
    public void stop() {
        running = false;
        log.info("Job engine stopping: workerId={}, waiting up to {} ms for running jobs",
                worker.id(), properties.getShutdownTimeoutMs());
        dispatcher.shutdown();
        log.info("Job engine stopped: workerId={}", worker.id());
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public boolean isAutoStartup() {
        return properties.isEnabled();
    }
}
