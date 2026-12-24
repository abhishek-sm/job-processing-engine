package com.abhi.jobengine.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * A row of {@code tenant_execution_lock}: the tenant's single execution slot. Free when
 * {@code jobId} is null.
 *
 * @param leaseExpired evaluated by the database clock when the row was read
 */
public record TenantExecutionLock(
        String tenantId,
        UUID jobId,
        String lockedBy,
        Instant leaseUntil,
        long fencingToken,
        boolean leaseExpired) {

    public boolean isFree() {
        return jobId == null;
    }
}
