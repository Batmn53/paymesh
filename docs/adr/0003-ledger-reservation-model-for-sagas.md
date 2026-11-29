# ADR 0003: Ledger Reservation Model for Distributed Sagas

- **Status:** Accepted
- **Date:** 2026-11-27
- **Phase:** 1 (Schema Design; Saga Execution Implemented in Phase 5)

## Context

In Phase 5, the `orchestrator-service` will coordinate a multi-service payment saga over gRPC:
1. `Reserve` funds in `ledger-service`.
2. `Clear` payment in `settlement-service`.
3. `Capture` reserved funds in `ledger-service` on success, or `Release` (compensate) reserved funds on failure/timeout-confirmed decline.

If reservations were modeled only as an off-ledger `reserved_balance_minor` column on `accounts`, money in flight would sit outside `journal_entries`, breaking the ability to verify every cent from the immutable journal alone and inviting drift between `balance_minor` and `reserved_balance_minor`.

## Decision

We model Saga reservations directly as double-entry journal moves through `ESCROW` accounts (`account_type = 'ESCROW'`, `allow_overdraft = FALSE`), tracked by `ledger_reservations`:

1. **`Reserve` (`tx_type = 'RESERVE'`):**
   - Lock `source_account_id` and `escrow_account_id` in canonical ascending UUID order (`SELECT ... FOR UPDATE`).
   - Post a balanced journal transaction: `DEBIT source_account_id`, `CREDIT escrow_account_id` (`amount_minor`).
   - Insert `ledger_reservations(status = 'RESERVED', reserve_tx_id = tx.id, resolution_tx_id = NULL)`.
   - Because `source_account` has `allow_overdraft = FALSE`, available funds are immediately reduced on `accounts.balance_minor` and protected against concurrent double-spend.

2. **`Capture` (`tx_type = 'CAPTURE'`):**
   - Lock reservation row + `escrow_account_id` and `destination_account_id` in canonical order; transition `RESERVED -> CAPTURED` (optimistic `version` + status check).
   - Post a balanced journal transaction: `DEBIT escrow_account_id`, `CREDIT destination_account_id` (`amount_minor`), and record `resolution_tx_id`.

3. **`Release` / Compensation (`tx_type = 'RELEASE'`):**
   - Transition `RESERVED -> RELEASED`.
   - Post a balanced compensating journal transaction with `reversal_of_tx_id = reserve_tx_id` (`UNIQUE`, guaranteeing at most one release per reservation): `DEBIT escrow_account_id`, `CREDIT source_account_id`, and record `resolution_tx_id`.

4. **Database State-Transition, Expiry & Journal Binding Constraints (`V1`–`V3`):**
   - `ledger_reservations` enforces `CHECK`: `RESERVED` must have `resolution_tx_id IS NULL`; `CAPTURED` and `RELEASED` must have a non-null `resolution_tx_id <> reserve_tx_id`.
   - `reserve_tx_id` and `resolution_tx_id` are both `UNIQUE` and linked via composite `(tx_id, currency)` foreign keys to `journal_transactions`.
   - **`V3` exact journal-to-reservation binding:** `BEFORE INSERT` / `BEFORE UPDATE` triggers and a `DEFERRABLE INITIALLY DEFERRED` constraint trigger (`verify_reservation_journal_binding()`) verify that `reserve_tx_id` and `resolution_tx_id` are created in the same SQL transaction (`created_xid = pg_current_xact_id()`) and move **exact** `amount_minor` across **exact** `(source, escrow, destination)` accounts in 2 entries. `verify_journal_transaction_balanced()` also rejects any orphan `RESERVE`, `CAPTURE`, or `RELEASE` transaction not bound to a reservation row.
   - **Expiry semantics (`V3` + `V4`):** `CAPTURE` is rejected using PostgreSQL wall-clock `clock_timestamp()` **after all row locks (`ledger_reservations` + `accounts`) are acquired** (rather than transaction-start `now()`), so a capture delayed behind row lock contention past `expires_at` cannot succeed (`ERRCODE 23514` / HTTP `422 RESERVATION_EXPIRED`). `RELEASE` remains allowed after expiry so expired holds can always return funds to the source account. No automatic expiry sweeper runs in Phase 2.
   - **No `REVERSAL` of `CAPTURE` (`V4`):** Reversing a settled `CAPTURE` back into `ESCROW` would leave `ledger_reservations.status = 'CAPTURED'` and permanently trap funds in escrow with no way to release them. `V4` and `TransferService` therefore reject `REVERSAL` of `CAPTURE` (`422 REVERSAL_NOT_ALLOWED` / SQLSTATE `23514`); post-capture refunds must be posted as a new `TRANSFER` from merchant to customer. Invariant checks verify that every `ESCROW` account's `balance_minor` equals the sum of `amount_minor` across its `RESERVED` reservations.

5. **Sharded Escrow Accounts to Avoid Hot-Row Contention:**
   - A single global `ESCROW` account per currency would become a hot row lock across concurrent sagas. Instead, Phase 5 will provision sharded escrow accounts (`SYSTEM_ESCROW_<CCY>_00..15`) selected deterministically by hashing `source_account_id` so concurrent reservations spread across shards.

## Consequences

- **Zero off-ledger balances:** Every reserved, captured, and released minor unit is represented in `journal_entries`, keeping the ledger invariant (`accounts.balance_minor = SUM(CREDIT) - SUM(DEBIT)` and global sum `= 0`) true at every point in time—including mid-saga.
- **Single-use resolution:** `UNIQUE (reserve_tx_id)` and `UNIQUE (resolution_tx_id)` plus `status = 'RESERVED'` guards prevent double-capture or capture-after-release races.
- **Trade-off:** Requires 2 journal transactions (4 entries) per completed saga instead of 1, which is an intentional cost for full double-entry auditability of in-flight holds.

