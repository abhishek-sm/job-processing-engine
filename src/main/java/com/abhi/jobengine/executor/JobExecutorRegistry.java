package com.abhi.jobengine.executor;

import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.dto.JobParameterBean;
import com.abhi.jobengine.exception.NoJobExecutorException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.aop.support.AopUtils;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Maps each {@link JobType} to its one {@link JobExecutor}, built from the executor beans in the
 * context. Construction fails, and with it application startup, if two executors claim the same
 * type or an executor's parameter class does not match the type's {@link JobParameterBean} slot.
 * A type with no executor is only logged at startup; its jobs fail permanently when run.
 */
@Slf4j
@Component
public class JobExecutorRegistry {

    private final Map<JobType, JobExecutor<?>> executors;

    public JobExecutorRegistry(List<JobExecutor<?>> executorBeans) {
        Map<JobType, JobExecutor<?>> byType = new EnumMap<>(JobType.class);
        for (JobExecutor<?> executor : executorBeans) {
            JobType jobType = executor.jobType();
            if (jobType == null) {
                throw new IllegalStateException("JobExecutor " + name(executor) + " declares no job type");
            }
            Class<?> expected = JobParameterBean.parameterTypeFor(jobType);
            if (expected != null && !expected.equals(executor.parameterType())) {
                throw new IllegalStateException("JobExecutor " + name(executor) + " for job type " + jobType
                        + " declares parameter type " + executor.parameterType() + ", expected " + expected.getName());
            }
            JobExecutor<?> previous = byType.putIfAbsent(jobType, executor);
            if (previous != null) {
                throw new IllegalStateException("Duplicate JobExecutor registrations for job type " + jobType
                        + ": " + name(previous) + " and " + name(executor)
                        + ". Each job type must map to exactly one executor.");
            }
        }
        this.executors = Collections.unmodifiableMap(byType);

        Set<JobType> missing = EnumSet.allOf(JobType.class);
        missing.removeAll(byType.keySet());
        if (!missing.isEmpty()) {
            log.warn("No JobExecutor registered for job types {}; such jobs will fail permanently", missing);
        }
        log.info("Registered job executors: {}", byType.keySet());
    }

    public Optional<JobExecutor<?>> find(JobType jobType) {
        return Optional.ofNullable(executors.get(jobType));
    }

    /** The executor for {@code jobType}, or {@link NoJobExecutorException} if none is registered. */
    public JobExecutor<?> require(JobType jobType) {
        return find(jobType).orElseThrow(() -> new NoJobExecutorException(jobType));
    }

    public Set<JobType> supportedJobTypes() {
        return executors.keySet();
    }

    private static String name(JobExecutor<?> executor) {
        return AopUtils.getTargetClass(executor).getName();
    }
}
