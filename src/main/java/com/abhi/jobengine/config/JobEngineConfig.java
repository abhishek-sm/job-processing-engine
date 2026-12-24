package com.abhi.jobengine.config;

import com.abhi.jobengine.dispatcher.WorkerIdentity;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Wires the job engine. Scheduling is always enabled; the poller and recovery check
 * {@code job-engine.enabled} (through {@code JobEngineLifecycle}) on every tick.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@EnableConfigurationProperties(JobEngineProperties.class)
public class JobEngineConfig {

    @Bean
    public WorkerIdentity workerIdentity(JobEngineProperties properties) {
        return WorkerIdentity.resolve(properties.getWorkerId());
    }
}
