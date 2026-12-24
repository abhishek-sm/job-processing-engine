-- Schema for the job processing engine: immutable submission order, the per-tenant execution
-- slot, and the indexes used by claiming and recovery.

-- 1. Immutable submission order (the tenant FIFO key).
-- A database sequence rather than created_at: created_at comes from the JVM clock of whichever
-- instance accepted the request, so clock skew between instances could order a job that was
-- submitted after another one's acknowledgement before it. Existing rows are numbered in
-- (created_at, id) order so their relative order is unchanged.
CREATE SEQUENCE jobs_submission_seq AS BIGINT;

ALTER TABLE jobs ADD COLUMN submission_seq BIGINT;

UPDATE jobs j
SET submission_seq = o.seq
FROM (SELECT id, row_number() OVER (ORDER BY created_at, id) AS seq FROM jobs) o
WHERE j.id = o.id;

SELECT setval('jobs_submission_seq', COALESCE((SELECT max(submission_seq) FROM jobs), 0) + 1, false);

ALTER TABLE jobs
    ALTER COLUMN submission_seq SET DEFAULT nextval('jobs_submission_seq'),
    ALTER COLUMN submission_seq SET NOT NULL;

ALTER SEQUENCE jobs_submission_seq OWNED BY jobs.submission_seq;

-- 2. Per-tenant execution slot. One row per tenant, created on the first claim. While a job runs,
-- job_id/locked_by/lease_until name the owner; fencing_token increases on every claim and is
-- copied to jobs.fencing_token, so writes from a worker whose claim was superseded are rejected.
-- Every engine transaction locks this row before the tenant's job rows (fixed lock order).
CREATE TABLE tenant_execution_lock (
    tenant_id     VARCHAR(100) NOT NULL,
    job_id        UUID,
    locked_by     VARCHAR(255),
    lease_until   TIMESTAMPTZ,
    acquired_at   TIMESTAMPTZ,
    fencing_token BIGINT       NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_tenant_execution_lock PRIMARY KEY (tenant_id),
    -- Either the slot is free (all owner columns NULL) or fully owned (all set).
    CONSTRAINT ck_tenant_execution_lock_owner CHECK (
        (job_id IS NULL AND locked_by IS NULL AND lease_until IS NULL AND acquired_at IS NULL)
        OR (job_id IS NOT NULL AND locked_by IS NOT NULL AND lease_until IS NOT NULL
            AND acquired_at IS NOT NULL)),
    CONSTRAINT ck_tenant_execution_lock_fencing_token CHECK (fencing_token >= 0)
);

-- Recovery: find held slots whose lease has expired.
CREATE INDEX ix_tenant_execution_lock_lease
    ON tenant_execution_lock (lease_until)
    WHERE job_id IS NOT NULL;

-- 3. Defence in depth: the database itself refuses a second RUNNING job for a tenant, even if
-- the slot logic had a bug.
CREATE UNIQUE INDEX ux_jobs_one_running_per_tenant
    ON jobs (tenant_id)
    WHERE job_status = 'RUNNING';

-- 4. Head-of-tenant lookup: a tenant's unfinished jobs in submission order.
CREATE INDEX ix_jobs_tenant_active_order
    ON jobs (tenant_id, submission_seq)
    WHERE job_status IN ('PENDING', 'RETRY_WAIT', 'RUNNING');

-- 5. Recovery: RUNNING jobs whose lease has expired.
CREATE INDEX ix_jobs_running_lease
    ON jobs (lease_until)
    WHERE job_status = 'RUNNING';

-- 6. V1's global (priority, next_run_at, created_at) order is not the dispatch order: within a
-- tenant jobs run strictly by submission_seq. Nothing queries it, so stop maintaining it.
DROP INDEX ix_jobs_runnable;
