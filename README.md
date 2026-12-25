
# Multi-Tenant Parallel Job Processing Engine

A production-style, database-backed asynchronous job processing engine built with Java 21 and Spring Boot. It accepts jobs through a REST API, persists them in PostgreSQL, and processes them asynchronously with a bounded worker pool — supporting multi-tenancy, strict per-tenant FIFO ordering, automatic retries with exponential backoff, lease-based heartbeats, crash recovery, and safe multi-instance coordination.

## Table of contents

- [Who is this for](#who-is-this-for)
- [Key features](#key-features)
- [Technology stack](#technology-stack)
- [Architecture overview](#architecture-overview)
- [How it works](#how-it-works)
- [Job lifecycle](#job-lifecycle)
- [REST API](#rest-api)
- [Configuration](#configuration)
- [Getting started](#getting-started)
- [Running tests](#running-tests)
- [Project structure](#project-structure)
- [Development status](#development-status)
- [Current limitations](#current-limitations)

## Who is this for

- **Backend engineers** looking for a reference implementation of a database-backed job queue with real concurrency guarantees (not just an in-memory queue).
- **Teams evaluating job processing patterns** who want to understand polling-based dispatch, lease/heartbeat ownership, fencing tokens, and crash recovery — all implemented against PostgreSQL without external brokers.
- **Anyone building a multi-tenant SaaS backend** that needs per-tenant sequential processing with cross-tenant parallelism.
- **Students and learners** studying distributed systems patterns (at-least-once delivery, idempotency, exponential backoff, fencing) in a real, tested codebase.

This is **not** a drop-in replacement for Kafka, RabbitMQ, or Celery. It is a self-contained engine that uses PostgreSQL as the sole coordination layer, designed for workloads where the database is already the bottleneck boundary and an external broker would add unnecessary operational complexity.

## Key features

- **Database as the single source of truth** — jobs are persisted before the API responds; no work is lost on crash.
- **Multi-tenant isolation** — different tenants run in parallel; jobs within one tenant execute strictly one at a time in submission order.
- **Polling-based dispatch** — a configurable poller discovers pending jobs and hands them to a bounded thread pool.
- **Atomic claiming with `SELECT ... FOR UPDATE SKIP LOCKED`** — safe across multiple application instances sharing one database.
- **Lease-based heartbeats** — a dedicated thread renews leases; if a worker dies, recovery reclaims the job.
- **Fencing tokens** — every worker write is conditional on `(job_id, locked_by, fencing_token)`, so a stale worker whose lease was taken over cannot corrupt state.
- **Automatic retries with exponential backoff and jitter** — retryable failures are retried up to a configurable limit; permanent failures fail immediately.
- **Crash recovery** — a periodic recovery task finds expired leases and moves interrupted jobs to retry or failed.
- **Typed, validated payloads** — each job type has its own parameter class with Bean Validation constraints, enforced at submission.
- **Idempotent submission** — an optional `idempotencyKey` per tenant prevents duplicate jobs via a partial unique index.
- **Plug-in executor model** — one `JobExecutor` bean per job type; the registry fails startup on duplicates.
- **Full REST API** — create, read, update, delete, list/filter/paginate jobs, with Swagger UI documentation.
- **Graceful shutdown** — running jobs get a configurable timeout to finish; unstarted claims are released.

## Technology stack

| Layer | Technology | Version |
|---|---|---|
| Language | Java | 21 |
| Framework | Spring Boot | 4.1.1 |
| Build tool | Maven (with Maven Wrapper) | |
| Database | PostgreSQL | 16 |
| ORM / Data access | Spring Data JPA (Hibernate 7) + Spring JDBC | |
| Migrations | Flyway | |
| Validation | Jakarta Bean Validation (Hibernate Validator) | |
| API docs | Springdoc OpenAPI (Swagger UI) | 3.1.1 |
| Connection pool | HikariCP | |
| Code generation | Lombok | |
| Containerization | Docker Compose | |
| Testing | JUnit 5, Testcontainers (PostgreSQL), Awaitility | |

## Architecture overview

```
                          ┌─────────────────────────────────────────────────┐
                          │              Application Instance               │
                          │                                                 │
  HTTP client ──POST───►  │  JobController ──► JobService ──► JobRepository │
                          │       (REST API)      (validation)    (JPA)     │
                          │                                                 │
                          │  ┌─────────────────────────────────────────┐    │
                          │  │           Processing Engine             │    │
                          │  │                                         │    │
                          │  │  JobPoller (scheduled, every 30s)       │    │
                          │  │       │                                 │    │
                          │  │       ▼                                 │    │
                          │  │  JobExecutionCoordinator (claim tx)     │    │
                          │  │       │                                 │    │
                          │  │       ▼                                 │    │
                          │  │  JobDispatcher (thread pool, 10 workers)│    │
                          │  │       │                                 │    │
                          │  │       ▼                                 │    │
                          │  │  JobExecutionService ──► JobExecutor    │    │
                          │  │       │                   (per type)    │    │
                          │  │       ▼                                 │    │
                          │  │  JobRetryService (outcome recording)    │    │
                          │  │                                         │    │
                          │  │  JobHeartbeatScheduler (every 10s)      │    │
                          │  │  JobRecoveryService (every 30s)         │    │
                          │  └─────────────────────────────────────────┘    │
                          └──────────────────────┬──────────────────────────┘
                                                 │
                                                 ▼
                                          ┌─────────────┐
                                          │  PostgreSQL  │
                                          │   (jobs,     │
                                          │    tenant_   │
                                          │    execution │
                                          │    _lock)    │
                                          └─────────────┘
```

Multiple instances connect to the same database. The engine coordinates entirely through SQL row locks and conditional updates — no in-memory distributed locks, no external message broker.

## How it works

### 1. Job submission

A client POSTs a job with a `tenantId`, `jobType`, and typed `payload`. The service validates the payload against the job type's parameter class, persists the job as `PENDING`, and returns `201 Created` with the job in the response body. The database assigns a `submission_seq` via a sequence, which determines the strict FIFO order within the tenant.

### 2. Polling and claiming

Every 30 seconds (configurable), the poller:
1. Checks how many worker slots are free.
2. Queries for **claim candidates** — the FIFO head of each tenant (lowest `submission_seq` among unfinished jobs), filtered to `PENDING` or `RETRY_WAIT`, due now, with no active tenant slot.
3. For each candidate, runs a **claim transaction**:
   - Locks the `tenant_execution_lock` row with `FOR UPDATE SKIP LOCKED` (creating it on first use).
   - Verifies the slot is free.
   - Locks the job row with `FOR UPDATE SKIP LOCKED`.
   - Re-checks the job is still eligible and is the tenant's FIFO head.
   - Takes the slot, increments the fencing token, marks the job `RUNNING`.
4. Only after the transaction commits is the job handed to a worker thread.

### 3. Execution

On a worker thread:
1. `markStarted()` records `started_at` and renews the lease.
2. The `JobExecutorRegistry` resolves the executor for the job type.
3. The JSONB payload is deserialized into the typed parameter class.
4. The executor runs **outside any transaction**.
5. On success → `SUCCEEDED`. On failure → retry or fail (see below).

### 4. Heartbeats and fencing

A dedicated daemon thread renews every active job's lease every 10 seconds. Each renewal is a conditional `UPDATE` matching `(job_id, locked_by, fencing_token)`. If the update matches nothing, the job was already recovered — the execution is flagged as ownership-lost and renewals stop. The executor can check this via `context.isOwnershipLost()` or `context.ensureOwnership()`.

**Delivery is at least once, not exactly once.** Fencing prevents a stale worker from writing to this database, but it cannot stop it from acting on external systems. Executors must be idempotent.

### 5. Retries

When an executor throws:
- `JobFailureClassifier` decides if the error is retryable.
- **Retryable + attempts left** → `RETRY_WAIT` with exponential backoff: `min(maxDelay, initialDelay * multiplier^(attempt-1))`, reduced by random jitter.
- **Retryable + attempts exhausted** → `FAILED`.
- **`PermanentJobFailureException`** → `FAILED` immediately, no retry.

A job in `RETRY_WAIT` blocks its tenant's queue (strict FIFO), becoming eligible again when `next_run_at` passes.

### 6. Crash recovery

Every 30 seconds, every instance scans for expired leases:
1. Finds tenants with an expired slot lease or `RUNNING` jobs with expired leases.
2. Locks the tenant's slot row (`SKIP LOCKED`) and re-checks expiry.
3. If the job is still `RUNNING` with the same fencing token → the worker is dead. Moves the job to `RETRY_WAIT` (with backoff) or `FAILED` (if no attempts left). Clears ownership columns so the dead worker's writes match nothing.
4. Frees the slot so the tenant's next job can run.

### 7. Tenant ordering

- Within a tenant, jobs run **one at a time, strictly in submission order** (`submission_seq`).
- A tenant's **head** is its earliest unfinished job. Only the head can be claimed.
- Different tenants run fully in parallel.
- `priority` decides which tenant's head is claimed first when capacity is short — it never reorders jobs within a tenant.

## Job lifecycle

```
PENDING ─── claim ───► RUNNING ─── success ───► SUCCEEDED
   │                      │  ▲
   │          retryable   │  │ claim
   │          failure or  ▼  │
   │          lease      RETRY_WAIT
   │          expiry
   │                      │
   │       permanent      │
   │       failure or     │
   │       attempts       ▼
   │       exhausted    FAILED
   │
   └──── cancel ────► CANCELLED
```

| Status | Meaning |
|---|---|
| `PENDING` | Waiting to be picked up by a worker |
| `RUNNING` | Claimed by a worker and currently executing |
| `RETRY_WAIT` | Failed with a retryable error; eligible again after `next_run_at` |
| `SUCCEEDED` | Completed successfully (terminal) |
| `FAILED` | Exhausted attempts or non-retryable error (terminal) |
| `CANCELLED` | Cancelled before execution (terminal) |

## REST API

Base path: `/api/v1/jobs`

| Method | Path | Description |
|---|---|---|
| `POST` | `/api/v1/jobs` | Submit a new job |
| `GET` | `/api/v1/jobs/{id}` | Get a job by ID |
| `PUT` | `/api/v1/jobs/{id}` | Update a `PENDING` or `RETRY_WAIT` job |
| `DELETE` | `/api/v1/jobs/{id}` | Delete any job that is not `RUNNING` |
| `GET` | `/api/v1/jobs` | List jobs with filtering and pagination |

**Interactive API docs**: `http://localhost:8080/swagger-ui/index.html`

### Example: submit a job

```bash
curl -X POST http://localhost:8080/api/v1/jobs \
  -H "Content-Type: application/json" \
  -d '{
    "tenantId": "acme-corp",
    "jobType": "GENERATE_REPORT",
    "payload": {
      "generateReportParameters": {
        "reportType": "CUSTOMER_SUMMARY",
        "startDate": "2026-01-01",
        "endDate": "2026-01-31",
        "format": "CSV"
      }
    },
    "priority": 5,
    "maxAttempts": 3,
    "idempotencyKey": "report-jan-2026"
  }'
```

### Job types

| Type | Parameter class | Description |
|---|---|---|
| `GENERATE_REPORT` | `generateReportParameters` | Builds a tenant-specific report for a date range |
| `UPDATE_CUSTOMERS` | `updateCustomersParameters` | Applies bulk updates to customer records |
| `RECONCILE_TRANSACTIONS` | `reconcileTransactionsParameters` | Matches transactions against an external source |
| `AGGREGATE_DAILY_METRICS` | `aggregateDailyMetricsParameters` | Rolls up raw data into daily metrics |

Each job type has a typed, validated parameter class. The payload must contain exactly one parameter object matching the job type.

## Configuration

All engine properties use the `job-engine.*` prefix and are validated at startup.

| Property | Default | Description |
|---|---|---|
| `enabled` | `true` | Enable polling, execution and recovery on this instance |
| `worker-id` | generated | Instance identity written to `locked_by` |
| `polling-interval-ms` | `30000` | How often to poll for new jobs (ms) |
| `initial-delay-ms` | `5000` | Delay before the first poll after startup (ms) |
| `worker-pool-size` | `10` | Number of worker threads |
| `queue-capacity` | `10` | Bounded hand-off queue of the worker pool |
| `max-jobs-per-poll` | `10` | Maximum jobs claimed per poll cycle |
| `default-max-attempts` | `3` | Default retry limit for new jobs |
| `heartbeat-interval-ms` | `10000` | How often the lease is renewed (ms) |
| `lease-duration-ms` | `60000` | Lease validity; must be at least 2x `heartbeat-interval-ms` |
| `recovery-interval-ms` | `30000` | How often to scan for expired leases (ms) |
| `recovery-batch-size` | `100` | Max tenants recovered per pass |
| `shutdown-timeout-ms` | `30000` | Grace period for running jobs on shutdown (ms) |
| `retry.initial-delay-ms` | `5000` | First retry delay (ms) |
| `retry.max-delay-ms` | `300000` | Maximum retry delay cap (ms) |
| `retry.multiplier` | `2.0` | Exponential backoff multiplier |
| `retry.jitter-factor` | `0.1` | Random jitter applied to retry delays |

The datasource reads `DB_URL`, `DB_USERNAME` and `DB_PASSWORD` environment variables. Defaults in `application.properties` match the `compose.yaml` for local development.

## Getting started

### Prerequisites

- **JDK 21** or later
- **Docker Desktop** (for PostgreSQL and Testcontainers)
- **Git**

### 1. Clone the repository

```bash
git clone https://github.com/abhishek-sm/job-processing-engine.git
cd job-processing-engine
```

### 2. Start PostgreSQL

```bash
docker compose up -d postgres
```

This starts a PostgreSQL 16 container on **port 5433** (not the default 5432).

### 3. Run the application

Linux / macOS:
```bash
./mvnw spring-boot:run
```

Windows PowerShell:
```powershell
.\mvnw.cmd spring-boot:run
```

### 4. Verify

- Health check: http://localhost:8080/actuator/health
- Swagger UI: http://localhost:8080/swagger-ui/index.html
- OpenAPI JSON: http://localhost:8080/v3/api-docs

## Running tests

PostgreSQL must be running for the API tests, and Docker must be running for the engine integration tests (they use Testcontainers).

```bash
# All tests
./mvnw test

# Single test class
./mvnw test -Dtest=JobControllerTests

# Single test method
./mvnw test -Dtest=JobClaimingIntegrationTests#claimRespectsFifoOrder
```

If you see `invalid value for parameter "TimeZone": "Asia/Calcutta"`, pass UTC:
```bash
./mvnw test "-DargLine=-Duser.timezone=UTC"
```

### Test categories

- **API tests** (`JobControllerTests`, `JobRepositoryTests`): `@SpringBootTest` / `@DataJpaTest` against the docker-compose PostgreSQL. Transactional, rolled back after each test.
- **Engine integration tests** (`JobClaimingIntegrationTests`, `JobProcessingIntegrationTests`, `JobRecoveryIntegrationTests`, `MultiInstanceEngineIntegrationTests`): run against a Testcontainers PostgreSQL 16 instance. Drive `pollOnce()` and `recoverOnce()` directly for deterministic testing.
- **Unit tests** (`JobStatusTests`, `JobRetryServiceTests`, `JobFailureClassifierTests`, `JobExecutorRegistryTests`, etc.): test individual components in isolation.

## Project structure

```
src/main/java/com/abhi/jobengine/
├── config/              # JobEngineProperties, JobEngineConfig, OpenApiConfig
├── controller/          # JobController (REST API)
├── dispatcher/          # Engine core: JobPoller, JobDispatcher, JobExecutionCoordinator,
│                        #   JobHeartbeatScheduler, JobEngineLifecycle, ActiveExecution, WorkerIdentity
├── domain/              # Job entity, JobStatus, JobType, ClaimedJob, TenantExecutionLock
├── dto/                 # CreateJobRequest, UpdateJobRequest, JobResponse, JobParameterBean, PageResponse
├── exception/           # Domain exceptions and GlobalExceptionHandler
├── executor/            # JobExecutor interface, JobExecutorRegistry, placeholder executors
├── repository/          # JobRepository (JPA), JobLifecycleRepository (JDBC), TenantExecutionLockRepository
└── service/             # JobService, JobExecutionService, JobRecoveryService, JobRetryService, etc.

src/main/resources/
├── application.properties
└── db/migration/
    ├── V1__create_jobs_table.sql
    └── V2__add_tenant_execution_lock_and_submission_order.sql

src/test/java/com/abhi/jobengine/
├── controller/          # API integration tests
├── dispatcher/          # Engine claiming, processing, dispatch tests
├── service/             # Recovery, retry, failure classification tests
├── executor/            # Registry tests
├── domain/              # Status transition tests
├── dto/                 # Parameter bean tests
├── config/              # Properties validation tests
├── support/             # Test infrastructure (EngineIntegrationTest, Testcontainers, test payloads)
└── MultiInstanceEngineIntegrationTests.java
```

## Development status

- [x] Initial project setup and PostgreSQL container
- [x] Database schema with Flyway migrations
- [x] Job submission and management REST API (CRUD + filtering + pagination)
- [x] Typed, validated job payloads (`JobParameterBean`)
- [x] Idempotent submission (per-tenant `idempotencyKey`)
- [x] Job executor registry with plug-in model
- [x] Configurable polling and dispatch with backpressure
- [x] Atomic claiming with `SELECT ... FOR UPDATE SKIP LOCKED`
- [x] Tenant-aware parallel execution with strict per-tenant FIFO ordering
- [x] Lease-based heartbeats and fencing tokens
- [x] Automatic retries with exponential backoff and jitter
- [x] Crash recovery for expired leases
- [x] Graceful shutdown with claim release
- [x] Integration and concurrency tests (Testcontainers)
- [x] Multi-instance coordination tests
- [x] Swagger UI / OpenAPI documentation
- [ ] Real executor implementations (current ones are placeholders that only log)
- [ ] Cancel endpoint (`PENDING -> CANCELLED` is in the state machine but not exposed)
- [ ] Metrics and observability (Micrometer / Prometheus)
- [ ] Performance benchmarks

## Current limitations

1. **Placeholder executors** — the four executors (`GenerateReportJobExecutor`, etc.) only log a message. Real implementations must be idempotent, and long-running ones should call `context.ensureOwnership()` between units of work.

2. **No cancel API** — the `PENDING -> CANCELLED` transition exists in the state machine, but there is no REST endpoint to trigger it yet.

3. **Polling scalability** — candidate discovery runs `DISTINCT ON (tenant_id)` over all unfinished jobs on each poll. This works well for moderate backlogs (thousands of jobs). Very large backlogs (millions) would benefit from a materialized per-tenant head pointer.

4. **Connection pool sizing** — the HikariCP pool is capped at 10 connections, equal to the default worker pool size. Each worker doing database work holds a connection. If you change `worker-pool-size`, size `hikari.maximum-pool-size` to match.

5. **At-least-once delivery** — fencing tokens prevent stale workers from corrupting this database, but cannot prevent them from acting on external systems after losing their lease. Executors must be idempotent.

6. **No built-in metrics** — there is no Micrometer/Prometheus integration yet for monitoring job throughput, queue depth, or worker utilization.

7. **Single database** — all coordination goes through one PostgreSQL instance. This is a deliberate design choice (no external broker), but it means PostgreSQL is the throughput ceiling.
