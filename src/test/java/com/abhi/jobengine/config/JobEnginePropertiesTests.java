package com.abhi.jobengine.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

class JobEnginePropertiesTests {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfig.class);

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(JobEngineProperties.class)
    static class PropertiesConfig {
    }

    @Test
    void bindsDefaultsAndOverrides() {
        runner.withPropertyValues("job-engine.worker-pool-size=4", "job-engine.retry.multiplier=3.5")
                .run(context -> {
                    JobEngineProperties properties = context.getBean(JobEngineProperties.class);
                    assertThat(properties.isEnabled()).isTrue();
                    assertThat(properties.getWorkerPoolSize()).isEqualTo(4);
                    assertThat(properties.getPollingIntervalMs()).isEqualTo(30_000);
                    assertThat(properties.getLeaseDurationMs()).isEqualTo(60_000);
                    assertThat(properties.getHeartbeatIntervalMs()).isEqualTo(10_000);
                    assertThat(properties.getRetry().getMultiplier()).isEqualTo(3.5);
                    assertThat(properties.getRetry().getMaxDelayMs()).isEqualTo(300_000);
                });
    }

    @Test
    void rejectsOutOfRangeValues() {
        assertInvalid("workerPoolSize", "job-engine.worker-pool-size=0");
        assertInvalid("maxJobsPerPoll", "job-engine.max-jobs-per-poll=-1");
        assertInvalid("queueCapacity", "job-engine.queue-capacity=0");
        assertInvalid("defaultMaxAttempts", "job-engine.default-max-attempts=11");
        assertInvalid("jitterFactor", "job-engine.retry.jitter-factor=1.5");
        assertInvalid("multiplier", "job-engine.retry.multiplier=0.5");
    }

    @Test
    void rejectsLeaseThatAHeartbeatCannotKeepAlive() {
        assertInvalid("lease-duration-ms must be at least twice heartbeat-interval-ms",
                "job-engine.heartbeat-interval-ms=10000", "job-engine.lease-duration-ms=15000");
    }

    @Test
    void rejectsMaxRetryDelayBelowInitialDelay() {
        assertInvalid("retry.max-delay-ms must not be less than retry.initial-delay-ms",
                "job-engine.retry.initial-delay-ms=10000", "job-engine.retry.max-delay-ms=5000");
    }

    private void assertInvalid(String expectedMessagePart, String... properties) {
        runner.withPropertyValues(properties).run(context -> assertThat(context).hasFailed()
                .getFailure().rootCause().hasMessageContaining(expectedMessagePart));
    }
}
