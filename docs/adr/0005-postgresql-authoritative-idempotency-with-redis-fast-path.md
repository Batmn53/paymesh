# ADR 0005: PostgreSQL-Authoritative Idempotency with Redis Fast Path

- **Status:** Accepted
- **Date:** 2026-11-29
- **Phase:** 3 (Idempotency)

## Context

Phase 2 provides atomic single-transaction double-entry ledger updates, but network drops, client retries, and concurrent duplicate submissions can still execute a transfer or funding request twice. We need HTTP idempotency semantics that guarantee **at-most-once ledger effect per `(caller_id, operation, idempotency_key)`** within the retention window, remain correct if Redis is slow, paused, restarted, flushed, or holds stale/corrupt data, and keep transient failures retryable.

## Decision

### 1. PostgreSQL Authority & Same-Transaction Commit
- PostgreSQL table `idempotency_records` (Flyway migration `V5`) is the sole authority.
- Inside `LedgerTransactionExecutor` (`READ COMMITTED`, `lock_timeout = 2s`, `statement_timeout = 5s`), an idempotency record is inserted and committed **in the exact same database transaction** as all ledger mutations (`accounts`, `journal_transactions`, `journal_entries`, `ledger_reservations`).
- A crash before `COMMIT` rolls back both the ledger write and the idempotency record, allowing clean retry with the same `Idempotency-Key`. Once `COMMIT` succeeds, both the ledger effect and the stored response are durable together.
- `idempotency_records` is protected by `BEFORE UPDATE OR DELETE` and `BEFORE TRUNCATE` database triggers (`ledger_app` has `SELECT, INSERT, DELETE` only, zero `UPDATE` grant): `UPDATE` and `TRUNCATE` are always forbidden, and `DELETE` is rejected unless `OLD.expires_at <= clock_timestamp()`.

### 2. Concurrency Serialization (`pg_advisory_xact_lock`) & Pool Saturation Trade-Off
- Rather than committing a two-phase `IN_PROGRESS` row before opening the ledger transaction (which requires lease timeouts/reapers for zombie rows after JVM crashes and breaks single-transaction atomicity), we serialize concurrent requests sharing a key with a transaction-scoped 64-bit PostgreSQL advisory lock:
  `SELECT pg_advisory_xact_lock(hashtextextended(caller_id || '|' || operation || '|' || idempotency_key, 0))`.
- The first caller holds the advisory lock for the duration of the SQL transaction and commits; concurrent duplicates block on `pg_advisory_xact_lock` up to `lock_timeout` (`2s`), then wake up under `READ COMMITTED` and read the newly committed `idempotency_records` row to replay the exact original outcome.
- **Trade-off (connection pool holding):** Each waiting duplicate holds a HikariCP database connection while waiting on `pg_advisory_xact_lock`. Under extreme duplicate bursts exceeding `spring.datasource.hikari.maximum-pool-size` (`10` default), excess callers wait up to `connection-timeout` (`2s`) and fail fast with retryable `503 DB_POOL_TIMEOUT` (or `503 LOCK_TIMEOUT` if a single lock wait exceeds `2s`), leaving exactly one ledger effect in PostgreSQL. A Redis distributed lock was rejected for Phase 3 because Redis cannot guarantee correctness across pauses, split-brain, or evictions; PostgreSQL already owns transactional atomicity.

### 3. Canonical Request Hash & Key Scope
- Key scope is `(caller_id, operation, idempotency_key)`.
- `canonicalHash = SHA-256(operation + "\n" + canonicalPathTarget + "\n" + canonicalSortedJsonBody)` serialized via Jackson 3 (`SORT_PROPERTIES_ALPHABETICALLY`, `ORDER_MAP_ENTRIES_BY_KEYS`, UTC ISO-8601 `Instant`).
- Same key + matching hash returns the stored status, `Location` header, and body with `Idempotency-Replayed: true`.
- Same key + different hash is rejected with **`422 Unprocessable Entity` (`IDEMPOTENCY_PAYLOAD_MISMATCH`)** without modifying the ledger or stored record.

### 4. Explicit Allow-List of Storable Outcomes (Savepoint Isolation)
- **Successes (`200`, `201`):** Always stored in `idempotency_records`.
- **Deterministic domain rejections (`404`, `409`, `422`):** Domain work runs inside a JDBC `Savepoint` while the outer transaction holds `pg_advisory_xact_lock`. Only an **explicit, closed allow-list** of deterministic business exceptions (`StorableBusinessOutcomeAllowList` — e.g., `INSUFFICIENT_FUNDS`, `ACCOUNT_INACTIVE`, `CURRENCY_MISMATCH`, `INVALID_ACCOUNT_TYPE`, `REVERSAL_NOT_ALLOWED`, `RESERVATION_EXPIRED`, `ALREADY_REVERSED`, `RESERVATION_KEY_CONFLICT`, `RESERVATION_STATE_CONFLICT`, `STATUS_VERSION_CONFLICT`, `ACCOUNT_NOT_FOUND`, `TRANSACTION_NOT_FOUND`, `RESERVATION_NOT_FOUND`, `ACCOUNT_CONFLICT`, `NON_ZERO_CLOSE_BALANCE`, `BALANCE_OVERFLOW`) triggers `rollbackToSavepoint`, commits an `idempotency_records` rejection row with the `ProblemDetail` payload, and replays identically on retries so an already-rejected payment attempt cannot unexpectedly debit later after a top-up.
- **Never stored (always retryable):**
  - Pre-transaction input/header errors (`400`: `MISSING_IDEMPOTENCY_KEY`, `INVALID_IDEMPOTENCY_KEY`, `INVALID_CALLER_ID`, `VALIDATION_ERROR`, `LedgerValidationException`) and `422 IDEMPOTENCY_PAYLOAD_MISMATCH`.
  - **Deadlocks (`40P01`), lock timeouts (`55P03`), Hikari pool timeouts (`DB_POOL_TIMEOUT`), unknown `SQLException` / `DataAccessException`s, `LedgerTransientException`, unexpected runtime exceptions, and `COMMIT` failures.** These roll back cleanly (without entering the allow-list) and preserve full retryability with the same `Idempotency-Key`.

### 5. Endpoint Coverage, Retention & Post-Expiry Retry Risk
- **`Idempotency-Key` required:** `POST /api/v1/funding`, `POST /api/v1/transfers`, `POST /api/v1/transactions/{id}/reversals`, `POST /api/v1/reservations`, `POST /api/v1/reservations/{id}/capture`, and `POST /api/v1/reservations/{id}/release`.
- **`Idempotency-Key` optional (honored when present):** `POST /api/v1/accounts`, `PATCH /api/v1/accounts/{id}/status`.
- **Retention:** PostgreSQL retains records for `24h` (`expires_at`), pruned in bounded batches of `1000` by `IdempotencyCleanupScheduler`. Redis caches entries for `1h` capped at the remaining PostgreSQL TTL.
- **Post-expiry risk:** After `expires_at` (`24h`), expired rows become eligible for deletion/reuse. A very late retry of `POST /api/v1/funding` or `POST /api/v1/transfers` after `24h` will execute as a new transfer; client/orchestrator retry budgets must stay strictly below `24h` (seconds/minutes), backed by `referenceId` reconciliation in Phase 6. `RESERVE`, `CAPTURE`, `RELEASE`, and `REVERSAL` remain protected past `24h` by permanent `ledger_reservations` (`reservation_key`, terminal status) and `uq_journal_reversal_once` constraints.

### 6. Redis Fast-Path Resilience & Backup/Restore Risk
- Redis (`StringRedisTemplate` with Lettuce `100ms` connect timeout, `150ms` command timeout, `DisconnectedBehavior.REJECT_COMMANDS`, and `management.health.redis.enabled=false`) is queried **before** opening a DB transaction and written **only after** PostgreSQL commits.
- If Redis is down, paused/slow, flushed, or contains corrupt JSON, an expired `expiresAt`, or a hash mismatch, `ledger-service` ignores/evicts the Redis entry and defers to PostgreSQL without degrading `/actuator/health/readiness`.
- Keys are namespaced with `ledger_instance_metadata.instance_id` (generated once in `V5`).
- **Operational Risk (PostgreSQL Restore vs. Redis Fast Path):** If PostgreSQL is recreated from scratch, `V5` generates a new `instance_id` automatically. However, **if PostgreSQL is restored from an older backup or point-in-time recovery (PITR) snapshot, `ledger_instance_metadata.instance_id` stays the same**, and Redis could hold post-backup cached `200`/`201` responses for ledger transactions that no longer exist in PostgreSQL. **Operators MUST flush Redis (`FLUSHALL` or `DEL paymesh:ledger:*`) after any PostgreSQL backup/snapshot restore before serving traffic.**

### 7. Known Limitation: Unauthenticated `X-Caller-Id`
- `X-Caller-Id` is client-supplied and **unauthenticated**. It provides cooperative key-namespace scoping (for example isolating callers/services using UUIDs or shared test keys), **not** security or authorization.
- Anyone who knows or guesses a caller's `X-Caller-Id`, operation, `Idempotency-Key`, and matching request body can replay that caller's stored response. Production multi-tenant deployments must derive `caller_id` from an authenticated principal (mTLS identity, signed JWT subject, or API gateway assertion) rather than trusting an unauthenticated header.

## Consequences

- **Strong Consistency:** Zero split-brain between idempotency records and ledger entries; PostgreSQL ACID commit binds both.
- **Fault Tolerance:** Redis downtime or eviction adds PostgreSQL read latency only, never duplicate debits or readiness outages.
- **Operational Discipline Required:** Client retry windows must stay well inside the `24h` PostgreSQL TTL, Redis must be flushed after any PostgreSQL restore, and real auth must replace trusted `X-Caller-Id` before untrusted external exposure.
