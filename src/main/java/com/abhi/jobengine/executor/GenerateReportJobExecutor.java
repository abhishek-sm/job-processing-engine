package com.abhi.jobengine.executor;

import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.dto.JobParameterBean.GenerateReportParameters;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** Placeholder for {@link JobType#GENERATE_REPORT}: will build the requested report. Logs only; no business logic yet. */
@Component
public class GenerateReportJobExecutor extends PlaceholderJobExecutor<GenerateReportParameters> {

    public GenerateReportJobExecutor(ObjectProvider<PlaceholderExecutionHook> hook) {
        super(JobType.GENERATE_REPORT, GenerateReportParameters.class, hook);
    }
}
