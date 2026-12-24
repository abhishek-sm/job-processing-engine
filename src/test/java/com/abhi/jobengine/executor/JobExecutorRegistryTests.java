package com.abhi.jobengine.executor;

import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.dto.JobParameterBean.GenerateReportParameters;
import com.abhi.jobengine.dto.JobParameterBean.UpdateCustomersParameters;
import com.abhi.jobengine.exception.NoJobExecutorException;
import com.abhi.jobengine.exception.PermanentJobFailureException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JobExecutorRegistryTests {

    private static final ObjectProvider<PlaceholderExecutionHook> NO_HOOK =
            new StaticListableBeanFactory().getBeanProvider(PlaceholderExecutionHook.class);

    private static List<JobExecutor<?>> placeholders() {
        return List.of(new GenerateReportJobExecutor(NO_HOOK), new UpdateCustomersJobExecutor(NO_HOOK),
                new ReconcileTransactionsJobExecutor(NO_HOOK), new AggregateDailyMetricsJobExecutor(NO_HOOK));
    }

    @Test
    void mapsEveryJobTypeToItsExecutor() {
        JobExecutorRegistry registry = new JobExecutorRegistry(placeholders());

        assertThat(registry.supportedJobTypes()).containsExactlyInAnyOrder(JobType.values());
        assertThat(registry.require(JobType.GENERATE_REPORT)).isInstanceOf(GenerateReportJobExecutor.class);
        assertThat(registry.require(JobType.UPDATE_CUSTOMERS)).isInstanceOf(UpdateCustomersJobExecutor.class);
        assertThat(registry.require(JobType.RECONCILE_TRANSACTIONS)).isInstanceOf(ReconcileTransactionsJobExecutor.class);
        assertThat(registry.require(JobType.AGGREGATE_DAILY_METRICS)).isInstanceOf(AggregateDailyMetricsJobExecutor.class);
    }

    @Test
    void rejectsTwoExecutorsForTheSameJobType() {
        List<JobExecutor<?>> executors = List.of(new GenerateReportJobExecutor(NO_HOOK), new AnotherReportExecutor());

        assertThatThrownBy(() -> new JobExecutorRegistry(executors))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Duplicate JobExecutor registrations for job type GENERATE_REPORT")
                .hasMessageContaining(GenerateReportJobExecutor.class.getName())
                .hasMessageContaining(AnotherReportExecutor.class.getName());
    }

    @Test
    void duplicateExecutorBeansFailApplicationStartup() {
        new ApplicationContextRunner()
                .withUserConfiguration(DuplicateExecutorsConfig.class)
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause()
                        .hasMessageContaining("Duplicate JobExecutor registrations for job type GENERATE_REPORT"));
    }

    @Test
    void rejectsExecutorWhoseParameterTypeDoesNotMatchTheJobType() {
        assertThatThrownBy(() -> new JobExecutorRegistry(List.of(new MismatchedExecutor())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("expected " + GenerateReportParameters.class.getName());
    }

    @Test
    void missingExecutorIsAControlledPermanentFailure() {
        JobExecutorRegistry registry = new JobExecutorRegistry(List.of(new GenerateReportJobExecutor(NO_HOOK)));

        assertThat(registry.find(JobType.UPDATE_CUSTOMERS)).isEmpty();
        assertThatThrownBy(() -> registry.require(JobType.UPDATE_CUSTOMERS))
                .isInstanceOf(NoJobExecutorException.class)
                .isInstanceOf(PermanentJobFailureException.class)
                .hasMessage("No JobExecutor is registered for job type UPDATE_CUSTOMERS");
    }

    static class AnotherReportExecutor implements JobExecutor<GenerateReportParameters> {
        @Override
        public JobType jobType() {
            return JobType.GENERATE_REPORT;
        }

        @Override
        public Class<GenerateReportParameters> parameterType() {
            return GenerateReportParameters.class;
        }

        @Override
        public void execute(JobExecutionContext context, GenerateReportParameters parameters) {
        }
    }

    static class MismatchedExecutor implements JobExecutor<UpdateCustomersParameters> {
        @Override
        public JobType jobType() {
            return JobType.GENERATE_REPORT;
        }

        @Override
        public Class<UpdateCustomersParameters> parameterType() {
            return UpdateCustomersParameters.class;
        }

        @Override
        public void execute(JobExecutionContext context, UpdateCustomersParameters parameters) {
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class DuplicateExecutorsConfig {
        @Bean
        GenerateReportJobExecutor generateReportJobExecutor(ObjectProvider<PlaceholderExecutionHook> hook) {
            return new GenerateReportJobExecutor(hook);
        }

        @Bean
        AnotherReportExecutor anotherReportExecutor() {
            return new AnotherReportExecutor();
        }

        @Bean
        JobExecutorRegistry jobExecutorRegistry(List<JobExecutor<?>> executors) {
            return new JobExecutorRegistry(executors);
        }
    }
}
