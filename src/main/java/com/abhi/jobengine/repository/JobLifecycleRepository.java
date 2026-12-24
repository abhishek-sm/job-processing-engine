package com.abhi.jobengine.repository;

import com.abhi.jobengine.domain.ClaimedJob;
import com.abhi.jobengine.domain.JobStatus;
import com.abhi.jobengine.domain.JobType;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Conditional SQL for the engine's side of the job lifecycle.
 *
 * <p>The engine never loads {@code Job} entities: every change is a single {@code UPDATE} whose
 * {@code WHERE} clause states the expected status, and for a worker's writes also the expected
 * owner ({@code locked_by}) and {@code fencing_token}. An update that matches no row means the
 * job changed underneath the caller, and the caller backs off. This keeps engine writes immune
 * to stale persistence-context state; the REST API keeps using JPA but locks the row
 * ({@code SELECT ... FOR UPDATE}) before it changes a job, so the two never interleave on a row.
 *
 * <p>Every transition is checked against {@link JobStatus#requireTransitionTo} before the SQL
 * runs. These statements set {@code updated_at} themselves because JPA callbacks do not fire.
 * Times come from the database clock. All methods must run inside a transaction, after the
 * tenant's {@code tenant_execution_lock} row has been locked.
 */
@Repository
@RequiredArgsConstructor
public class JobLifecycleRepository {

    private static final String LOCKED_JOB_COLUMNS = """
            id, tenant_id, job_status, job_type, attempt_count, max_attempts, fencing_token, submission_seq,
            locked_by, next_run_at <= now() AS due,
            (lease_until IS NULL OR lease_until < now()) AS lease_expired""";

    private static final RowMapper<LockedJob> LOCKED_JOB_MAPPER = (rs, rowNum) -> new LockedJob(
            rs.getObject("id", UUID.class),
            rs.getString("tenant_id"),
            JobStatus.valueOf(rs.getString("job_status")),
            JobType.valueOf(rs.getString("job_type")),
            rs.getInt("attempt_count"),
            rs.getInt("max_attempts"),
            rs.getLong("fencing_token"),
            rs.getLong("submission_seq"),
            rs.getString("locked_by"),
            rs.getBoolean("due"),
            rs.getBoolean("lease_expired"));

    /** Condition: the row is still RUNNING under this worker's claim. */
    private static final String OWNED_BY_WORKER = """
            id = :jobId AND job_status = 'RUNNING' AND locked_by = :workerId AND fencing_token = :fencingToken""";

    private static final String LEASE_FROM_NOW = "now() + :leaseMs * interval '1 millisecond'";

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * The FIFO head of each tenant that could be claimed now, highest priority first. A tenant's
     * head is its unfinished job with the lowest {@code submission_seq}. A tenant is skipped when
     * its head is RUNNING, when its head is not yet due (for example waiting for a retry, so later
     * jobs cannot overtake it), or when its slot is held. Reads without locks; the claim
     * transaction re-checks everything.
     */
    public List<ClaimCandidate> findClaimCandidates(int limit) {
        return jdbc.query("""
                SELECT h.id, h.tenant_id
                FROM (SELECT DISTINCT ON (tenant_id) id, tenant_id, job_status, next_run_at, priority, submission_seq
                      FROM jobs
                      WHERE job_status IN (:active)
                      ORDER BY tenant_id, submission_seq) h
                WHERE h.job_status IN (:claimable)
                  AND h.next_run_at <= now()
                  AND NOT EXISTS (SELECT 1 FROM tenant_execution_lock l
                                  WHERE l.tenant_id = h.tenant_id AND l.job_id IS NOT NULL)
                ORDER BY h.priority DESC, h.submission_seq
                LIMIT :limit""",
                new MapSqlParameterSource("active", JobStatus.names(JobStatus.ACTIVE))
                        .addValue("claimable", JobStatus.names(JobStatus.CLAIMABLE))
                        .addValue("limit", limit),
                (rs, rowNum) -> new ClaimCandidate(rs.getObject("id", UUID.class), rs.getString("tenant_id")));
    }

    /** Row-locks the job, or returns empty if it is gone or locked by another transaction. */
    public Optional<LockedJob> lockSkipLocked(UUID jobId) {
        return jdbc.query("SELECT " + LOCKED_JOB_COLUMNS + " FROM jobs WHERE id = :jobId FOR UPDATE SKIP LOCKED",
                new MapSqlParameterSource("jobId", jobId), LOCKED_JOB_MAPPER).stream().findFirst();
    }

    /** Row-locks the job, waiting for other transactions; empty if it does not exist. */
    public Optional<LockedJob> lock(UUID jobId) {
        return jdbc.query("SELECT " + LOCKED_JOB_COLUMNS + " FROM jobs WHERE id = :jobId FOR UPDATE",
                new MapSqlParameterSource("jobId", jobId), LOCKED_JOB_MAPPER).stream().findFirst();
    }

    /**
     * Whether something must run before {@code job}: another RUNNING job of the tenant, or an
     * unfinished job submitted earlier (including one waiting for a retry).
     */
    public boolean hasJobAhead(LockedJob job) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM jobs
                               WHERE tenant_id = :tenantId AND id <> :jobId
                                 AND (job_status = 'RUNNING'
                                      OR (job_status IN (:claimable) AND submission_seq < :submissionSeq)))""",
                new MapSqlParameterSource("tenantId", job.tenantId())
                        .addValue("jobId", job.id())
                        .addValue("claimable", JobStatus.names(JobStatus.CLAIMABLE))
                        .addValue("submissionSeq", job.submissionSeq()),
                Boolean.class));
    }

    /**
     * Marks the locked job RUNNING for {@code workerId} under {@code fencingToken}, counting a new
     * attempt. {@code started_at} is set later, when a worker thread actually begins.
     */
    public Optional<ClaimedJob> markClaimed(LockedJob job, String workerId, long fencingToken, long leaseMs) {
        job.status().requireTransitionTo(JobStatus.RUNNING);
        return jdbc.query("""
                UPDATE jobs
                SET job_status = 'RUNNING', attempt_count = attempt_count + 1, locked_by = :workerId,
                    lease_until = %s, heartbeat = now(), fencing_token = :fencingToken,
                    completed_at = NULL, updated_at = now()
                WHERE id = :jobId AND job_status = :expectedStatus
                RETURNING id, tenant_id, job_type, attempt_count, max_attempts, fencing_token, locked_by,
                          payload::text AS payload_json""".formatted(LEASE_FROM_NOW),
                new MapSqlParameterSource("jobId", job.id())
                        .addValue("expectedStatus", job.status().name())
                        .addValue("workerId", workerId)
                        .addValue("fencingToken", fencingToken)
                        .addValue("leaseMs", leaseMs),
                (rs, rowNum) -> new ClaimedJob(
                        rs.getObject("id", UUID.class),
                        rs.getString("tenant_id"),
                        JobType.valueOf(rs.getString("job_type")),
                        rs.getInt("attempt_count"),
                        rs.getInt("max_attempts"),
                        rs.getLong("fencing_token"),
                        rs.getString("locked_by"),
                        job.status(),
                        rs.getString("payload_json"))).stream().findFirst();
    }

    /** Fails a waiting job that has no attempts left, without starting one. */
    public boolean failWithoutAttempt(LockedJob job, String errorMessage) {
        job.status().requireTransitionTo(JobStatus.FAILED);
        return jdbc.update("""
                UPDATE jobs
                SET job_status = 'FAILED', completed_at = now(), error_message = :errorMessage, updated_at = now()
                WHERE id = :jobId AND job_status = :expectedStatus""",
                new MapSqlParameterSource("jobId", job.id())
                        .addValue("expectedStatus", job.status().name())
                        .addValue("errorMessage", errorMessage)) == 1;
    }

    /** Records that a worker thread has begun the attempt, and renews the lease. */
    public boolean markStarted(ClaimedJob job, long leaseMs) {
        return jdbc.update("""
                UPDATE jobs
                SET started_at = now(), heartbeat = now(), lease_until = %s, updated_at = now()
                WHERE %s""".formatted(LEASE_FROM_NOW, OWNED_BY_WORKER),
                ownerParams(job).addValue("leaseMs", leaseMs)) == 1;
    }

    /** Heartbeat: renews the lease if the worker still owns the job. */
    public boolean renewLease(ClaimedJob job, long leaseMs) {
        return jdbc.update("""
                UPDATE jobs
                SET heartbeat = now(), lease_until = %s, updated_at = now()
                WHERE %s""".formatted(LEASE_FROM_NOW, OWNED_BY_WORKER),
                ownerParams(job).addValue("leaseMs", leaseMs)) == 1;
    }

    /** RUNNING to SUCCEEDED, if the worker still owns the job. */
    public boolean markSucceeded(ClaimedJob job) {
        JobStatus.RUNNING.requireTransitionTo(JobStatus.SUCCEEDED);
        return jdbc.update("""
                UPDATE jobs
                SET job_status = 'SUCCEEDED', completed_at = now(), locked_by = NULL, lease_until = NULL,
                    updated_at = now()
                WHERE %s""".formatted(OWNED_BY_WORKER),
                ownerParams(job)) == 1;
    }

    /** RUNNING to RETRY_WAIT, due again after {@code delayMs}, if the worker still owns the job. */
    public boolean markRetryWait(ClaimedJob job, long delayMs, String errorMessage) {
        JobStatus.RUNNING.requireTransitionTo(JobStatus.RETRY_WAIT);
        return jdbc.update("""
                UPDATE jobs
                SET job_status = 'RETRY_WAIT', next_run_at = now() + :delayMs * interval '1 millisecond',
                    error_message = :errorMessage, locked_by = NULL, lease_until = NULL, updated_at = now()
                WHERE %s""".formatted(OWNED_BY_WORKER),
                ownerParams(job).addValue("delayMs", delayMs).addValue("errorMessage", errorMessage)) == 1;
    }

    /** RUNNING to FAILED, if the worker still owns the job. */
    public boolean markFailed(ClaimedJob job, String errorMessage) {
        JobStatus.RUNNING.requireTransitionTo(JobStatus.FAILED);
        return jdbc.update("""
                UPDATE jobs
                SET job_status = 'FAILED', completed_at = now(), error_message = :errorMessage,
                    locked_by = NULL, lease_until = NULL, updated_at = now()
                WHERE %s""".formatted(OWNED_BY_WORKER),
                ownerParams(job).addValue("errorMessage", errorMessage)) == 1;
    }

    /**
     * Undoes a claim whose attempt never started (the job could not be handed to a worker): back
     * to the status it was claimed from, without counting the attempt.
     */
    public boolean revertClaim(ClaimedJob job) {
        JobStatus.RUNNING.requireTransitionTo(job.claimedFrom());
        return jdbc.update("""
                UPDATE jobs
                SET job_status = :claimedFrom, attempt_count = attempt_count - 1,
                    locked_by = NULL, lease_until = NULL, heartbeat = NULL, updated_at = now()
                WHERE %s""".formatted(OWNED_BY_WORKER),
                ownerParams(job).addValue("claimedFrom", job.claimedFrom().name())) == 1;
    }

    /**
     * Tenants that may need recovery: a held slot whose lease expired, or a RUNNING job whose
     * lease expired (or was never set).
     */
    public List<String> findTenantsNeedingRecovery(int limit) {
        return jdbc.queryForList("""
                SELECT tenant_id FROM tenant_execution_lock WHERE job_id IS NOT NULL AND lease_until < now()
                UNION
                SELECT tenant_id FROM jobs
                WHERE job_status = 'RUNNING' AND (lease_until IS NULL OR lease_until < now())
                LIMIT :limit""",
                new MapSqlParameterSource("limit", limit), String.class);
    }

    /**
     * Row-locks the tenant's RUNNING jobs whose lease has expired, except {@code excludedJobId}
     * (the slot's current owner, when its lease is valid). Ordered by id for a stable lock order.
     */
    public List<LockedJob> lockExpiredRunningJobs(String tenantId, UUID excludedJobId) {
        return jdbc.query("SELECT " + LOCKED_JOB_COLUMNS + """
                         FROM jobs
                        WHERE tenant_id = :tenantId AND job_status = 'RUNNING' AND id <> :excludedJobId
                          AND (lease_until IS NULL OR lease_until < now())
                        ORDER BY id
                        FOR UPDATE""",
                new MapSqlParameterSource("tenantId", tenantId)
                        .addValue("excludedJobId", excludedJobId != null ? excludedJobId : new UUID(0, 0)),
                LOCKED_JOB_MAPPER);
    }

    /**
     * Ends an attempt whose worker stopped heartbeating: RUNNING to RETRY_WAIT (due after
     * {@code delayMs}) or to FAILED, provided the row still carries the fencing token recovery
     * read. Ownership columns are cleared, so the old worker's conditional writes cannot match.
     */
    public boolean recoverAttempt(LockedJob job, JobStatus target, long delayMs, String errorMessage) {
        JobStatus.RUNNING.requireTransitionTo(target);
        String completion = target.isTerminal() ? "completed_at = now()," : "";
        return jdbc.update("""
                UPDATE jobs
                SET job_status = :target, next_run_at = now() + :delayMs * interval '1 millisecond', %s
                    error_message = :errorMessage, locked_by = NULL, lease_until = NULL, updated_at = now()
                WHERE id = :jobId AND job_status = 'RUNNING' AND fencing_token = :fencingToken"""
                        .formatted(completion),
                new MapSqlParameterSource("jobId", job.id())
                        .addValue("fencingToken", job.fencingToken())
                        .addValue("target", target.name())
                        .addValue("delayMs", delayMs)
                        .addValue("errorMessage", errorMessage)) == 1;
    }

    private static MapSqlParameterSource ownerParams(ClaimedJob job) {
        return new MapSqlParameterSource("jobId", job.id())
                .addValue("workerId", job.workerId())
                .addValue("fencingToken", job.fencingToken());
    }
}
