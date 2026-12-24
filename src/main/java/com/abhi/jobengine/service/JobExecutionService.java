package com.abhi.jobengine.service;

import com.abhi.jobengine.dispatcher.ActiveExecution;
import com.abhi.jobengine.dispatcher.JobExecutionCoordinator;
import com.abhi.jobengine.domain.ClaimedJob;
import com.abhi.jobengine.executor.JobExecutionContext;
import com.abhi.jobengine.executor.JobExecutor;
import com.abhi.jobengine.executor.JobExecutorRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * Runs one claimed attempt on a worker thread: confirms ownership, resolves the executor and
 * the typed parameters, executes outside any transaction, and records the outcome.
 *
 * <p>Nothing an executor throws can leave the job RUNNING: every {@link Throwable} is turned into
 * an outcome. If recording the outcome itself fails (database unreachable), the job stays
 * RUNNING only until its lease expires, after which recovery ends the attempt.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JobExecutionService {

    private final JobExecutionCoordinator coordinator;
    private final JobExecutorRegistry registry;
    private final JobPayloadResolver payloadResolver;
    private final JobRetryService retryService;

    public void execute(ActiveExecution execution) {
        ClaimedJob job = execution.job();
        try (var jobId = MDC.putCloseable("jobId", job.id().toString());
             var tenantId = MDC.putCloseable("tenantId", job.tenantId());
             var fencingToken = MDC.putCloseable("fencingToken", Long.toString(job.fencingToken()))) {
            run(execution);
        } catch (RuntimeException ex) {
            log.error("Could not record the outcome of job {}; recovery will end the attempt when the lease expires: {}",
                    job.id(), job, ex);
        }
    }

    private void run(ActiveExecution execution) {
        ClaimedJob job = execution.job();
        if (!coordinator.markStarted(job)) {
            execution.markFinished();
            log.warn("Execution ownership lost before start, job not executed: jobId={} tenantId={} jobType={} "
                    + "workerId={} fencingToken={}", job.id(), job.tenantId(), job.jobType(), job.workerId(),
                    job.fencingToken());
            return;
        }
        log.info("Job execution started: jobId={} tenantId={} jobType={} workerId={} attempt={}/{}",
                job.id(), job.tenantId(), job.jobType(), job.workerId(), job.attempt(), job.maxAttempts());

        Throwable failure = null;
        try {
            invoke(registry.require(job.jobType()), job, execution.context());
        } catch (Throwable ex) {
            failure = ex;
        } finally {
            execution.markFinished();
        }

        // Clear a pending interrupt (e.g. from shutdown) so the outcome can still be written.
        boolean interrupted = Thread.interrupted();
        try {
            if (failure == null) {
                if (coordinator.completeSucceeded(job)) {
                    log.info("Job execution completed: jobId={} tenantId={} jobType={} workerId={} attempt={}/{}",
                            job.id(), job.tenantId(), job.jobType(), job.workerId(), job.attempt(), job.maxAttempts());
                } else {
                    log.warn("Execution ownership lost, success not recorded: jobId={} tenantId={} jobType={} "
                            + "workerId={} fencingToken={}", job.id(), job.tenantId(), job.jobType(), job.workerId(),
                            job.fencingToken());
                }
            } else {
                retryService.handleFailure(job, failure);
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (failure instanceof VirtualMachineError error) {
            throw error;
        }
    }

    private <P> void invoke(JobExecutor<P> executor, ClaimedJob job, JobExecutionContext context) throws Exception {
        P parameters = payloadResolver.resolve(job, executor.parameterType());
        executor.execute(context, parameters);
    }
}
