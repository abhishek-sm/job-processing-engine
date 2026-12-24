package com.abhi.jobengine.domain;

import java.util.UUID;

/**
 * A job this worker has claimed: the committed result of a claim transaction. Every later write
 * for this attempt is conditional on {@code (id, workerId, fencingToken)} still matching the
 * database, so a copy held by a worker that lost ownership cannot change anything.
 *
 * @param attempt        1-based number of this attempt ({@code attempt_count} after the claim)
 * @param claimedFrom    status the job was claimed from, restored if dispatch fails
 * @param payloadJson    raw JSONB payload; never logged, as it may contain tenant data
 */
public record ClaimedJob(
        UUID id,
        String tenantId,
        JobType jobType,
        int attempt,
        int maxAttempts,
        long fencingToken,
        String workerId,
        JobStatus claimedFrom,
        String payloadJson) {

    /** Log-friendly identification, without the payload. */
    @Override
    public String toString() {
        return "ClaimedJob[jobId=" + id + ", tenantId=" + tenantId + ", jobType=" + jobType
                + ", attempt=" + attempt + "/" + maxAttempts + ", fencingToken=" + fencingToken
                + ", workerId=" + workerId + "]";
    }
}
