
# Multi-Tenant Parallel Job Processing Engine

A database-backed asynchronous job processing engine built with
Java 21, Spring Boot, PostgreSQL, and Java concurrency.

## Core goals

- Accept jobs through REST APIs.
- Persist jobs before acknowledging submission.
- Discover pending jobs using configurable polling.
- Execute jobs asynchronously using a bounded worker pool.
- Process different tenants concurrently.
- Enforce sequential execution within each tenant.
- Support retries, idempotency, and crash recovery.

## Technology stack

- Java 21
- Spring Boot
- PostgreSQL
- Spring JDBC / Spring Data JPA (Hibernate)
- Flyway
- Springdoc OpenAPI (Swagger UI)
- Docker Compose
- JUnit and Testcontainers

## Prerequisites

- JDK 21
- Docker Desktop
- Git

## Run locally

Start PostgreSQL:

    docker compose up -d postgres

Start the application:

    ./mvnw spring-boot:run

On Windows PowerShell:

    .\mvnw.cmd spring-boot:run

Check application health:

    http://localhost:8080/actuator/health

API documentation (Springdoc OpenAPI):

    http://localhost:8080/swagger-ui/index.html
    http://localhost:8080/v3/api-docs

## Development status

- [x] Initial project setup
- [x] PostgreSQL container configuration
- [x] Initial database migration
- [x] Job submission and management API (CRUD + pagination)
- [x] Job executor registry (placeholder executors; business logic pending)
- [x] Configurable polling and dispatch
- [x] Tenant-aware parallel execution
- [x] Retry and recovery mechanisms
- [x] Integration and concurrency tests (Testcontainers)
- [ ] Performance benchmarks

## Design principle

The database is the source of truth for job state.
Job claiming must be atomic, and tenant-level execution
must remain safe across multiple application instances.

## Processing engine

Each instance runs the same loop: a poller claims jobs, a bounded worker pool executes them,
a heartbeat thread renews leases, and a recovery task ends attempts whose worker died.
All coordination goes through PostgreSQL, so any number of instances can share one database.

### Tenant ordering semantics

- Within a tenant, jobs run **one at a time, strictly in submission order**. The order key is
  `jobs.submission_seq`, assigned by a database sequence on insert. It is not `created_at`, because
  that comes from the JVM clock of whichever instance accepted the request.
- A tenant's **head** is its unfinished (`PENDING`, `RETRY_WAIT`, `RUNNING`) job with the lowest
  `submission_seq`. Only the head can be claimed, and only once it is due (`next_run_at <= now()`).
  A head waiting in `RETRY_WAIT` blocks the tenant, so later jobs never overtake it.
- The next job becomes eligible when the head reaches `SUCCEEDED`, `FAILED` or `CANCELLED`, or is
  deleted.
- Different tenants run in parallel. `priority` only decides which tenants' heads are claimed
  first when capacity is short. It never reorders jobs within a tenant.
- Two submissions for the same tenant whose transactions overlap are ordered by sequence value.
  If the later-numbered one commits first, it may already be running when the earlier one becomes
  visible. Clients that need a strict order must wait for the first submission's response.

### Claiming and tenant slots

`tenant_execution_lock` holds one row per tenant: the active `job_id`, the owner (`locked_by`), a
`lease_until`, and a `fencing_token` that increases on every claim. A claim is one short
transaction:

1. Lock the tenant row with `FOR UPDATE SKIP LOCKED`, creating it on first use. Skip the tenant if
   another transaction holds the row or the slot is taken.
2. Lock the job row (`SKIP LOCKED`). Re-check that it is still `PENDING`/`RETRY_WAIT`, due, and that
   no `RUNNING` or earlier unfinished job of the tenant exists.
3. Take the slot, issue a new fencing token, and mark the job `RUNNING` (attempt + 1).

The job is handed to a worker only after this commits. No transaction or row lock is held while a
job executes. A partial unique index (`ux_jobs_one_running_per_tenant`) also makes PostgreSQL itself
reject a second `RUNNING` job for a tenant. Every engine transaction locks the tenant row before the
job row, which keeps the lock order fixed.

### Leases, heartbeats, fencing

Every write a worker makes (start, heartbeat, success, retry, failure, release) is a conditional
`UPDATE` that matches only if `(job_id, locked_by, fencing_token)` still match the tenant slot and
the job row. A worker whose job was recovered or re-claimed therefore cannot change anything. The
heartbeat runs on its own thread every `heartbeat-interval-ms`. When a renewal matches nothing,
the execution is flagged (`JobExecutionContext.isOwnershipLost()`) and renewals stop.

**Delivery is at least once, not exactly once.** Fencing protects this database, but it cannot
stop a paused worker that wakes up after losing its lease from acting on other systems.
Executors must be idempotent (for example, key their writes on the job ID). Where a downstream
resource supports it, pass `JobExecutionContext.fencingToken()` so it can reject stale writers.

### Retries and recovery

- Retryable failures move the job to `RETRY_WAIT` with
  `min(max-delay, initial-delay * multiplier^(attempt-1))`, reduced by up to `jitter-factor`.
  Once `max_attempts` is reached, the job goes to `FAILED`. `JobFailureClassifier` decides what is
  retryable. `PermanentJobFailureException`, including invalid payloads and missing executors,
  fails immediately.
- Every `recovery-interval-ms`, each instance looks for slots or `RUNNING` jobs whose lease has
  expired. It locks the tenant row (`SKIP LOCKED`), re-checks expiry and the fencing token, then
  moves the interrupted attempt to `RETRY_WAIT` (or `FAILED` if no attempts are left) and frees the
  slot. A valid lease is never reclaimed.

### Configuration (`job-engine.*`, validated at startup)

| Property | Default | Meaning |
|---|---|---|
| `enabled` | `true` | Poll, execute and recover on this instance |
| `worker-id` | generated | Instance identity written to `locked_by` |
| `polling-interval-ms` / `initial-delay-ms` | `30000` / `5000` | Poll cadence |
| `worker-pool-size` | `10` | Worker threads; also the claim limit per instance |
| `queue-capacity` | `10` | Bounded hand-off queue of the worker pool |
| `max-jobs-per-poll` | `10` | Claims per poll |
| `default-max-attempts` | `3` | For submissions without `maxAttempts` |
| `heartbeat-interval-ms` | `10000` | Lease renewal interval |
| `lease-duration-ms` | `60000` | Must be at least 2x the heartbeat interval |
| `recovery-interval-ms` / `recovery-batch-size` | `30000` / `100` | Recovery cadence and batch |
| `shutdown-timeout-ms` | `30000` | Grace period for running jobs on shutdown |
| `retry.initial-delay-ms` / `retry.max-delay-ms` | `5000` / `300000` | Backoff bounds |
| `retry.multiplier` / `retry.jitter-factor` | `2.0` / `0.1` | Backoff growth and jitter |

### Known limitations

- Placeholder executors only log. Real executors must be idempotent, and long-running ones should
  call `context.ensureOwnership()` between units of work.
- Candidate discovery scans every unfinished job (`DISTINCT ON (tenant_id)`) on each poll. That is
  fine for moderate backlogs. Very large backlogs would need a per-tenant head pointer.
- Each worker that does database work will hold a connection, and the Hikari pool (10) equals the
  default worker pool size. Size them together.
- There is no cancel endpoint yet, although `PENDING -> CANCELLED` is part of the state machine.
- A worker that finishes after its lease expired, but before recovery has run, may still record its
  outcome. Its fencing token is still current, so this is safe.
