package com.abhi.jobengine.executor;

import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.dto.JobParameterBean.UpdateCustomersParameters;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** Placeholder for {@link JobType#UPDATE_CUSTOMERS}: will apply bulk customer updates. Logs only; no business logic yet. */
@Component
public class UpdateCustomersJobExecutor extends PlaceholderJobExecutor<UpdateCustomersParameters> {

    public UpdateCustomersJobExecutor(ObjectProvider<PlaceholderExecutionHook> hook) {
        super(JobType.UPDATE_CUSTOMERS, UpdateCustomersParameters.class, hook);
    }
}
