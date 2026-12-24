package com.abhi.jobengine.service;

import com.abhi.jobengine.domain.ClaimedJob;
import com.abhi.jobengine.domain.JobType;
import com.abhi.jobengine.dto.JobParameterBean;
import com.abhi.jobengine.exception.InvalidJobPayloadException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.Comparator;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Reads a claimed job's stored JSONB payload into the executor's typed parameter object, using
 * the application's {@link JsonMapper} (the one {@link JobMapper} and Spring MVC use) and bean
 * validation. Applies the same rules as submission, again at run time, because the stored row
 * may have been written by an older version or edited directly. Any problem is an
 * {@link InvalidJobPayloadException}, a permanent failure. Error messages name fields, never
 * their values.
 */
@Component
@RequiredArgsConstructor
public class JobPayloadResolver {

    private final JsonMapper jsonMapper;
    private final Validator validator;

    public <P> P resolve(ClaimedJob job, Class<P> parameterType) {
        JobParameterBean payload = read(job);
        JobType jobType = job.jobType();
        String expectedField = JobParameterBean.parameterFieldFor(jobType);

        Set<JobType> supplied = payload.suppliedJobTypes();
        if (!supplied.equals(Set.of(jobType))) {
            throw new InvalidJobPayloadException(job.id(), "expected exactly '" + expectedField
                    + "' for job type " + jobType + ", but the payload has parameters for " + supplied);
        }
        Object parameters = payload.parametersFor(jobType);
        if (!parameterType.isInstance(parameters)) {
            throw new InvalidJobPayloadException(job.id(), "'" + expectedField + "' is not a "
                    + parameterType.getSimpleName());
        }
        Set<ConstraintViolation<Object>> violations = validator.validate(parameters);
        if (!violations.isEmpty()) {
            String problems = violations.stream()
                    .sorted(Comparator.comparing(violation -> violation.getPropertyPath().toString()))
                    .map(violation -> expectedField + "." + violation.getPropertyPath() + " " + violation.getMessage())
                    .collect(Collectors.joining(", "));
            throw new InvalidJobPayloadException(job.id(), problems);
        }
        return parameterType.cast(parameters);
    }

    private JobParameterBean read(ClaimedJob job) {
        if (job.payloadJson() == null) {
            throw new InvalidJobPayloadException(job.id(), "payload is missing");
        }
        try {
            JobParameterBean payload = jsonMapper.readValue(job.payloadJson(), JobParameterBean.class);
            if (payload == null) {
                throw new InvalidJobPayloadException(job.id(), "payload is JSON null");
            }
            return payload;
        } catch (JacksonException ex) {
            // The location only: Jackson's message can quote parts of the payload.
            String path = ex.getPath().stream()
                    .map(reference -> reference.getPropertyName() != null
                            ? reference.getPropertyName() : "[" + reference.getIndex() + "]")
                    .collect(Collectors.joining("."));
            throw new InvalidJobPayloadException(job.id(), "payload cannot be read as JobParameterBean"
                    + (path.isEmpty() ? "" : " at '" + path + "'"));
        }
    }
}
