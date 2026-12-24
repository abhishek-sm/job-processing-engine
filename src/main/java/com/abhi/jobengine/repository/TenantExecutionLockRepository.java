package com.abhi.jobengine.repository;

import com.abhi.jobengine.domain.ClaimedJob;
import com.abhi.jobengine.domain.TenantExecutionLock;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * SQL for {@code tenant_execution_lock}, the per-tenant execution slot. All methods must run
 * inside a transaction. Every engine transaction locks the tenant's slot row before any of the
 * tenant's job rows, which keeps the lock order fixed and rules out engine-internal deadlocks.
 * Lease times are computed with the database clock ({@code now()}), never the JVM's.
 */
@Repository
@RequiredArgsConstructor
public class TenantExecutionLockRepository {

    private static final String COLUMNS = """
            tenant_id, job_id, locked_by, lease_until, fencing_token,
            (lease_until IS NOT NULL AND lease_until < now()) AS lease_expired""";

    private static final RowMapper<TenantExecutionLock> ROW_MAPPER = (rs, rowNum) -> {
        OffsetDateTime leaseUntil = rs.getObject("lease_until", OffsetDateTime.class);
        return new TenantExecutionLock(
                rs.getString("tenant_id"),
                rs.getObject("job_id", UUID.class),
                rs.getString("locked_by"),
                leaseUntil == null ? null : leaseUntil.toInstant(),
                rs.getLong("fencing_token"),
                rs.getBoolean("lease_expired"));
    };

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * Row-locks the tenant's slot ({@code FOR UPDATE SKIP LOCKED}), creating it on first use.
     * Empty when another transaction holds the row, so callers never wait on each other.
     */
    public Optional<TenantExecutionLock> lockOrCreate(String tenantId) {
        Optional<TenantExecutionLock> locked = lockSkipLocked(tenantId);
        if (locked.isPresent()) {
            return locked;
        }
        // Missing, or locked by someone else. Inserting a row also locks it for this transaction.
        int inserted = jdbc.update("""
                INSERT INTO tenant_execution_lock (tenant_id) VALUES (:tenantId)
                ON CONFLICT (tenant_id) DO NOTHING""", new MapSqlParameterSource("tenantId", tenantId));
        return inserted == 1 ? lockSkipLocked(tenantId) : Optional.empty();
    }

    private Optional<TenantExecutionLock> lockSkipLocked(String tenantId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM tenant_execution_lock WHERE tenant_id = :tenantId"
                        + " FOR UPDATE SKIP LOCKED",
                new MapSqlParameterSource("tenantId", tenantId), ROW_MAPPER).stream().findFirst();
    }

    /**
     * Takes the free slot for {@code jobId} and returns the new fencing token. The token is one
     * more than both the slot's and the job's previous token, so it is strictly increasing per
     * tenant and per job even if a slot row was ever recreated. The caller must hold the row lock.
     */
    public long acquire(String tenantId, UUID jobId, String workerId, long previousJobToken, long leaseMs) {
        List<Long> tokens = jdbc.queryForList("""
                UPDATE tenant_execution_lock
                SET job_id = :jobId, locked_by = :workerId, acquired_at = now(),
                    lease_until = now() + :leaseMs * interval '1 millisecond',
                    fencing_token = GREATEST(fencing_token, :previousJobToken) + 1,
                    updated_at = now()
                WHERE tenant_id = :tenantId AND job_id IS NULL
                RETURNING fencing_token""",
                new MapSqlParameterSource("tenantId", tenantId)
                        .addValue("jobId", jobId)
                        .addValue("workerId", workerId)
                        .addValue("leaseMs", leaseMs)
                        .addValue("previousJobToken", previousJobToken),
                Long.class);
        if (tokens.isEmpty()) {
            throw new IllegalStateException("Execution slot of tenant " + tenantId + " is not free");
        }
        return tokens.getFirst();
    }

    /** Extends the lease if {@code job} still owns the slot. */
    public boolean renew(ClaimedJob job, long leaseMs) {
        return jdbc.update("""
                UPDATE tenant_execution_lock
                SET lease_until = now() + :leaseMs * interval '1 millisecond', updated_at = now()
                WHERE tenant_id = :tenantId AND job_id = :jobId AND locked_by = :workerId
                  AND fencing_token = :fencingToken""",
                ownerParams(job).addValue("leaseMs", leaseMs)) == 1;
    }

    /** Frees the slot if {@code job} still owns it. */
    public boolean release(ClaimedJob job) {
        return jdbc.update("""
                UPDATE tenant_execution_lock
                SET job_id = NULL, locked_by = NULL, lease_until = NULL, acquired_at = NULL, updated_at = now()
                WHERE tenant_id = :tenantId AND job_id = :jobId AND locked_by = :workerId
                  AND fencing_token = :fencingToken""",
                ownerParams(job)) == 1;
    }

    /**
     * Frees the slot on behalf of recovery, whoever holds it, provided it still holds
     * {@code jobId} under {@code fencingToken}. The caller must hold the row lock.
     */
    public boolean releaseExpired(String tenantId, UUID jobId, long fencingToken) {
        return jdbc.update("""
                UPDATE tenant_execution_lock
                SET job_id = NULL, locked_by = NULL, lease_until = NULL, acquired_at = NULL, updated_at = now()
                WHERE tenant_id = :tenantId AND job_id = :jobId AND fencing_token = :fencingToken""",
                new MapSqlParameterSource("tenantId", tenantId)
                        .addValue("jobId", jobId)
                        .addValue("fencingToken", fencingToken)) == 1;
    }

    /** Current state of a tenant's slot, without locking (for tests and diagnostics). */
    public Optional<TenantExecutionLock> find(String tenantId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM tenant_execution_lock WHERE tenant_id = :tenantId",
                new MapSqlParameterSource("tenantId", tenantId), ROW_MAPPER).stream().findFirst();
    }

    private static MapSqlParameterSource ownerParams(ClaimedJob job) {
        return new MapSqlParameterSource("tenantId", job.tenantId())
                .addValue("jobId", job.id())
                .addValue("workerId", job.workerId())
                .addValue("fencingToken", job.fencingToken());
    }
}
