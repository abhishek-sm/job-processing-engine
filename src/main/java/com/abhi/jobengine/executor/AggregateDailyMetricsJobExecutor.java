package com.abhi.jobengine.executor;

import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.dto.JobParameterBean.AggregateDailyMetricsParameters;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** Placeholder for {@link JobType#AGGREGATE_DAILY_METRICS}: will roll up daily metrics. Logs only; no business logic yet. */
@Component
public class AggregateDailyMetricsJobExecutor extends PlaceholderJobExecutor<AggregateDailyMetricsParameters> {

    public AggregateDailyMetricsJobExecutor(ObjectProvider<PlaceholderExecutionHook> hook) {
        super(JobType.AGGREGATE_DAILY_METRICS, AggregateDailyMetricsParameters.class, hook);
    }
}
