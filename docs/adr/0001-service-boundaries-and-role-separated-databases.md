# ADR 0001: Service Boundaries and Role-Separated Databases

- **Status:** Accepted
- **Date:** 2026-11-27
- **Phase:** 1 (Skeleton and Ledger Schema)

## Context

PayMesh needs to demonstrate genuine distributed-systems guarantees—double-entry ledger invariants, row-lock ordering, two-tier idempotency, transactional outbox, orchestrated sagas over gRPC with timeouts/compensation, Kafka consumer deduplication, and read-only reconciliation—without creating accidental complexity or artificial microservices.

We also need database isolation that prevents runtime application code from bypassing database-enforced invariants (e.g., disabling triggers or truncating append-only tables) while keeping local single-machine Docker Compose resource usage modest.

## Decision

### 1. Three Runtime Services + One Compile-Only Contract Module

1. **`paymesh-contracts` (compile-only library)**
   - Holds shared wire definitions (`.proto` schemas, Kafka event DTOs, correlation ID and currency validation utilities).
   - Contains **no** database entities, business logic, or Spring context beans.

2. **`ledger-service` (Phase 1+)**
   - **Boundary:** Financial system of record. Owns `accounts`, `journal_transactions`, `journal_entries`, `ledger_reservations`, and (in later phases) ledger-side idempotency and outbox tables.
   - **Why separate:** Ledger mutations require tight, short-lived `SELECT ... FOR UPDATE` transactions and strict PostgreSQL constraint triggers. Keeping it separate guarantees the ledger never holds database row locks across slow network calls or external saga steps.

3. **`orchestrator-service` (introduced in Phase 5)**
   - **Boundary:** Public payment workflow API and gRPC saga coordinator. Owns `payment_sagas`, `saga_step_log`, API-edge idempotency, deadlines, recovery workers, circuit breakers, and cross-service reconciliation checks.
   - **Why separate:** Long-lived saga state transitions, timeout ambiguity resolution, and retry scheduling have orthogonal scaling and failure profiles from atomic ledger posting.

4. **`settlement-service` (introduced in Phase 4/5)**
   - **Boundary:** Autonomous external-rail simulator (gRPC saga participant for clearing) and Kafka consumer/projection owner (`processed_events`, dead-letter handling).
   - **Why separate:** Provides a real network and database boundary for gRPC timeouts, unknown outcomes, compensation (`Release`), outbox relay consumption, and fault injection.

In Phase 1, only `paymesh-contracts`, `ledger-service`, and core infrastructure (`postgres`, `redis`, `kafka`) are built and deployed. `orchestrator-service` and `settlement-service` are added in their respective phases. **Prometheus, Grafana, and OpenTelemetry Collector are intentionally not in `docker-compose.yml` during Phase 1** (`OTEL_*_EXPORT_ENABLED=false` by default) and will be added in Phase 7 (Observability, benchmarks, README).

### 2. Single PostgreSQL Instance with Three Databases and Dual-Role Separation

We run one pinned PostgreSQL container (`postgres:17.12-alpine3.24`) hosting three isolated databases:
- `ledger_db`
- `orchestrator_db`
- `settlement_db`

`REVOKE ALL ON DATABASE ... FROM PUBLIC` and `REVOKE ALL ON SCHEMA public FROM PUBLIC` prevent cross-database and cross-role visibility, enforcing zero cross-service SQL joins.

Within each database, privileges are split between two non-superuser roles:
- **`<svc>_migrator`**: Owns `SCHEMA public` and all tables, sequences, functions, and triggers. Used **only** by Flyway during startup migrations.
- **`<svc>_app`**: Used by the Spring Boot runtime `DataSource`. Does **not** own any table or schema, so it cannot run `DROP TRIGGER`, `ALTER TABLE ... DISABLE TRIGGER`, `DROP TABLE`, or `CREATE OR REPLACE FUNCTION`. Receives minimal column-scoped DML grants (tightened in `V2`):
  - `SELECT, INSERT` only on append-only tables (`journal_transactions`, `journal_entries`).
  - `SELECT, INSERT` and column-restricted `UPDATE (status, balance_minor, version, updated_at)` on `accounts`.
  - `SELECT, INSERT` and column-restricted `UPDATE (status, resolution_tx_id, version, updated_at)` on `ledger_reservations`.
  - **Zero** `DELETE` or `TRUNCATE` privileges anywhere.

### 3. Pinned Compose Images & Loopback Port Bindings

| Component | Pinned Image | Why This Tag |
| :--- | :--- | :--- |
| PostgreSQL | `postgres:17.12-alpine3.24` | Matches approved plan; verified on Docker Hub and aligned with Testcontainers. |
| Redis | `redis:7.4.2-alpine3.21` | `redis:8.12-alpine3.23` from the initial draft does not exist on Docker Hub (`docker manifest inspect` failed); `7.4.2-alpine3.21` is verified and stable. |
| Kafka | `apache/kafka:3.9.2` | Uses the `3.9.2` JVM image in Compose so `/opt/kafka/bin/kafka-broker-api-versions.sh` can perform a real Kafka protocol healthcheck (`apache/kafka-native:3.9.2` omits `/opt/kafka/bin/*.sh` CLI scripts and is reserved for Testcontainers `KafkaContainer` in Phase 4). |
| `ledger-service` | `eclipse-temurin:21.0.6_7-jdk-alpine` / `jre-alpine` | Multi-stage build running as non-root `paymesh` user. |

All host-published Compose ports (`5432`, `6379`, `9092`, `8081`) bind strictly to `127.0.0.1` so local development infrastructure is never exposed on `0.0.0.0`.

## Consequences

- **Interview explainability:** Clean separation between DDL authority (`_migrator`) and runtime DML (`_app`) demonstrates defense-in-depth: even a SQL injection or compromised app pool cannot disable ledger triggers or truncate journal history.
- **Trade-off:** Using one PostgreSQL container instead of three reduces container RAM/CPU overhead on developer machines and CI while preserving strict logical database and role isolation. It assumes shared Postgres CPU/IOPS in local runs (acceptable for a single-machine learning platform; documented in benchmark metadata).

