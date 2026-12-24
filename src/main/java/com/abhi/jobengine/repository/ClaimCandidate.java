package com.abhi.jobengine.repository;

import java.util.UUID;

/** A tenant's FIFO head that looked claimable when the poller read it (unlocked, may be stale). */
public record ClaimCandidate(UUID jobId, String tenantId) {
}
