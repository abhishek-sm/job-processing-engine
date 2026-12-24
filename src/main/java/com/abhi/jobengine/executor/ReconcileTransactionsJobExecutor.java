package com.abhi.jobengine.executor;

import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.dto.JobParameterBean.ReconcileTransactionsParameters;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** Placeholder for {@link JobType#RECONCILE_TRANSACTIONS}: will reconcile transactions. Logs only; no business logic yet. */
@Component
public class ReconcileTransactionsJobExecutor extends PlaceholderJobExecutor<ReconcileTransactionsParameters> {

    public ReconcileTransactionsJobExecutor(ObjectProvider<PlaceholderExecutionHook> hook) {
        super(JobType.RECONCILE_TRANSACTIONS, ReconcileTransactionsParameters.class, hook);
    }
}
