# ADR 0004: Locking, Isolation Level, Status Versioning, and Deadlock Retry Strategy

- **Status:** Accepted
- **Date:** 2026-11-29
- **Phase:** 2 (Transfers and Concurrency)

## Context

Concurrent transfers, balance-mutating reservations, and administrative account freezes contend on shared `accounts` and `ledger_reservations` rows. We need:
1. Zero AB/BA deadlocks during opposite-direction transfers.
2. Zero overdrafts or lost balance updates under high contention.
3. Ability to freeze (`FROZEN`) a busy account immediately without starving against continuous balance increments.
4. Clear handling of PostgreSQL deadlocks (`40P01`), lock timeouts (`55P03`), and HikariCP pool timeouts.

## Decision

### 1. Isolation Level & Single-Query Canonical Lock Ordering
- All ledger write operations execute under PostgreSQL **`READ COMMITTED`** (`TransactionDefinition.ISOLATION_READ_COMMITTED`).
- Multi-account transfers, funding, reservations, and reversals lock all participating accounts in one SQL query:
  `SELECT ... FROM accounts WHERE id IN (:ids) ORDER BY id ASC FOR UPDATE`.
- Under `READ COMMITTED`, PostgreSQL waits for any concurrent holder and re-fetches the latest committed row version upon acquiring the lock. Ordering by PostgreSQL `uuid` (`ORDER BY id ASC`) guarantees a strict global lock order across all threads and avoids Java `UUID.compareTo()`'s signed 64-bit comparison discrepancy (`8xxxxxxx` sorting before `0xxxxxxx` in Java).

### 2. Global Lock Hierarchy Across Tables
- `CAPTURE` and `RELEASE` always acquire `ledger_reservations ... FOR UPDATE` **first**, and then lock `(escrow_account_id, destination_account_id)` or `(escrow_account_id, source_account_id)` via `ORDER BY id ASC FOR UPDATE`.
- Transfers and funding never lock `ledger_reservations`, so no table-level lock cycle exists between transfers and reservation resolutions, and `CAPTURE` racing `RELEASE` serializes cleanly on the single reservation row.

### 3. Separate `status_version` from `version`
- Money movements increment `accounts.version` on every transfer/reserve/capture/release/reversal. Requiring `expectedVersion` for an emergency freeze would cause repeated `409` retries on a hot wallet.
- `V3` adds `accounts.status_version`, incremented automatically by `enforce_account_update_rules()` **only** when `status` changes.
- `PATCH /api/v1/accounts/{id}/status` locks the account row (`FOR UPDATE`), checks optional `expectedStatusVersion` against `status_version`, and applies the transition—succeeding immediately even during continuous transfer load.

### 4. Timeouts, Deadlock-Only Retry & Pool Timeout Mapping
- Each transaction sets local session timeouts at entry: `set_config('lock_timeout', :lockTimeout, true)` (`2s` default) and `set_config('statement_timeout', :statementTimeout, true)` (`5s` default).
- `LedgerTransactionExecutor` runs retries **strictly outside** `TransactionTemplate` so a rolled-back PostgreSQL error never pollutes an active transaction (`25P02`):
  - **Deadlock (`40P01`):** Roll back the whole transaction, emit structured ECS `WARN` log (`deadlockDetected=true`) and increment `ledger.tx.deadlocks.total`, sleep bounded jittered backoff (`20ms * attempt + 0..20ms`), and retry the whole transaction up to `3` attempts (`503 DEADLOCK_RETRY_EXHAUSTED` if exhausted).
  - **Lock timeout (`55P03`):** Log (`lockTimeout=true`), increment `ledger.tx.lock_timeouts.total`, and **fail fast** with `503 LOCK_TIMEOUT` so overloaded accounts apply backpressure rather than amplifying tail latency.
  - **Connection pool timeout:** `CannotGetJdbcConnectionException` / `CannotCreateTransactionException` caused by pool wait timeout maps to `503 Service Unavailable` (`DB_POOL_TIMEOUT`).

### 5. Pre-Phase-3 Duplicate Retry Limitation
- Phase 2 implements atomic single-transaction ledger semantics without HTTP idempotency keys. If a client retries `POST /api/v1/transfers` or `POST /api/v1/funding` after a dropped response, a second transfer will execute. Two-tier idempotency (`Idempotency-Key` + Redis + PostgreSQL `idempotency_records`) is added in Phase 3.

## Consequences

- **Predictability:** Opposite-direction transfers never deadlock against each other, and account freezes never starve behind balance version bumps.
- **Safety:** Every retry re-executes the entire unit of work from a clean `READ COMMITTED` snapshot.
- **Trade-off:** Pessimistic `FOR UPDATE` serializes concurrent writes on the same hot account; this is intentional for strict balance consistency and is bounded by `lock_timeout` and `503` backpressure.
