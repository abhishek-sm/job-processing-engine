package com.abhi.jobengine.executor;

import com.abhi.jobengine.domain.JobType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Base for the placeholder executors: logs start and completion (or failure) and does no work.
 * The real business logic for each job type replaces these later.
 */
public abstract class PlaceholderJobExecutor<P> implements JobExecutor<P> {

    /** Logger of the concrete executor class. */
    private final Logger log = LoggerFactory.getLogger(getClass());

    private final JobType jobType;
    private final Class<P> parameterType;
    private final ObjectProvider<PlaceholderExecutionHook> hook;

    protected PlaceholderJobExecutor(JobType jobType, Class<P> parameterType,
                                     ObjectProvider<PlaceholderExecutionHook> hook) {
        this.jobType = jobType;
        this.parameterType = parameterType;
        this.hook = hook;
    }

    @Override
    public JobType jobType() {
        return jobType;
    }

    @Override
    public Class<P> parameterType() {
        return parameterType;
    }

    @Override
    public void execute(JobExecutionContext context, P parameters) throws Exception {
        log.info("Placeholder execution started: jobId={} tenantId={} jobType={} attempt={}",
                context.jobId(), context.tenantId(), context.jobType(), context.attempt());
        PlaceholderExecutionHook executionHook = hook.getIfAvailable();
        if (executionHook != null) {
            try {
                executionHook.onExecute(context, parameters);
            } catch (Exception ex) {
                // The failure itself is logged once, with context, by JobRetryService.
                log.info("Placeholder execution failed: jobId={} tenantId={} jobType={} reason={}",
                        context.jobId(), context.tenantId(), context.jobType(), ex.getClass().getSimpleName());
                throw ex;
            }
        }
        log.info("Placeholder execution completed: jobId={} tenantId={} jobType={}",
                context.jobId(), context.tenantId(), context.jobType());
    }
}
