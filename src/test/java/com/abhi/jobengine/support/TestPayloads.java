package com.abhi.jobengine.support;

import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.dto.JobParameterBean;

import java.time.LocalDate;
import java.util.List;

/** A valid payload for each job type. */
public final class TestPayloads {

    private TestPayloads() {
    }

    public static JobParameterBean valid(JobType jobType) {
        return switch (jobType) {
            case GENERATE_REPORT -> JobParameterBean.builder()
                    .generateReportParameters(JobParameterBean.GenerateReportParameters.builder()
                            .reportType("CUSTOMER_SUMMARY").format("CSV")
                            .startDate(LocalDate.of(2026, 1, 1)).endDate(LocalDate.of(2026, 1, 31)).build())
                    .build();
            case UPDATE_CUSTOMERS -> JobParameterBean.builder()
                    .updateCustomersParameters(JobParameterBean.UpdateCustomersParameters.builder()
                            .batchSize(500).updateType("REFRESH_SEGMENTS").build())
                    .build();
            case RECONCILE_TRANSACTIONS -> JobParameterBean.builder()
                    .reconcileTransactionsParameters(JobParameterBean.ReconcileTransactionsParameters.builder()
                            .startDate(LocalDate.of(2026, 1, 1)).endDate(LocalDate.of(2026, 1, 7))
                            .batchSize(1000).reconciliationMode("STRICT").build())
                    .build();
            case AGGREGATE_DAILY_METRICS -> JobParameterBean.builder()
                    .aggregateDailyMetricsParameters(JobParameterBean.AggregateDailyMetricsParameters.builder()
                            .businessDate(LocalDate.of(2026, 1, 31)).metricTypes(List.of("ACTIVE_CUSTOMERS")).build())
                    .build();
        };
    }
}
