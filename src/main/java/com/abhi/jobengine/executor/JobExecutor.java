package com.abhi.jobengine.executor;

import com.abhi.jobengine.domain.JobType;

/**
 * Runs jobs of one {@link JobType}. Implementations are Spring beans; {@link JobExecutorRegistry}
 * collects them at startup and refuses to start if two claim the same type.
 *
 * <p>The engine calls {@link #execute} on a worker thread, outside any transaction, after the
 * claim has been committed and only with parameters that have been read and validated from the
 * stored payload. Outcome handling:
 * <ul>
 *   <li>return normally: the job is {@code SUCCEEDED};</li>
 *   <li>throw {@link com.abhi.jobengine.exception.PermanentJobFailureException}: {@code FAILED}
 *       with no retry;</li>
 *   <li>throw anything else: classified by {@code JobFailureClassifier}, and if retryable the job
 *       waits in {@code RETRY_WAIT} with backoff until its attempts run out.</li>
 * </ul>
 * See {@link JobExecutionContext} for the at-least-once contract executors must honour.
 *
 * @param <P> parameter class, which must be the {@code JobParameterBean} nested class for
 *            {@link #jobType()}
 */
public interface JobExecutor<P> {

    JobType jobType();

    Class<P> parameterType();

    void execute(JobExecutionContext context, P parameters) throws Exception;
}
