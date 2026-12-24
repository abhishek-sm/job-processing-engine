package com.abhi.jobengine.exception;

import com.abhi.jobengine.domain.JobType;

/** No {@code JobExecutor} is registered for the job's type. Permanent. */
public class NoJobExecutorException extends PermanentJobFailureException {

    public NoJobExecutorException(JobType jobType) {
        super("No JobExecutor is registered for job type " + jobType);
    }
}
