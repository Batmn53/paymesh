# ADR 0002: Double-Entry Ledger Schema and Database-Level Invariants

- **Status:** Accepted
- **Date:** 2026-11-27
- **Phase:** 1 (Skeleton and Ledger Schema)

## Context

A payment ledger cannot rely solely on application-layer checks for financial integrity: concurrent transactions, bugs in new endpoints, ad-hoc SQL, or partial writes must never violate double-entry conservation, currency isolation, or append-only auditability.

Specifically, we must close five subtle database loopholes:
1. Deferred triggers attached only to `journal_entries` do not fire if a transaction inserts into `journal_transactions` with **zero** entries.
2. Row-level `BEFORE UPDATE OR DELETE` triggers do not block `TRUNCATE`.
3. Balance-only checks cannot detect appending a *balanced* entry pair to an already-committed `journal_transaction`, and wall-clock timestamps are unreliable under same-tick commits or concurrent sessions.
4. `SYSTEM_FUNDING` would become a single hot lock if used on normal transfers or load benchmarks.
5. Floating-point rounding and cross-currency entries must be structurally impossible.

## Decision

### 1. Integer Minor Units & Composite Currency Foreign Keys
- All monetary columns (`accounts.balance_minor`, `journal_entries.amount_minor`, `ledger_reservations.amount_minor`) are `BIGINT` minor units (e.g., cents). `journal_entries.amount_minor` enforces `CHECK (amount_minor > 0)`.
- `accounts` and `journal_transactions` declare `UNIQUE (id, currency)`. `journal_entries` uses composite foreign keys `(transaction_id, currency)` and `(account_id, currency)` so cross-currency entries are rejected by PostgreSQL before commit.

### 2. Liability-Account Sign Convention & `SYSTEM_FUNDING` Contention Policy
- Every account (`WALLET`, `MERCHANT`, `ESCROW`, `SYSTEM_FUNDING`) uses one uniform signed balance rule:
  $$\text{balance\_minor} = \sum \text{CREDIT} - \sum \text{DEBIT}$$
- Standard accounts enforce `allow_overdraft = FALSE` via `CHECK (allow_overdraft OR balance_minor >= 0)`.
- `SYSTEM_FUNDING` accounts enforce `allow_overdraft = TRUE` (`CHECK`), acting as the contra-liability issuer so the global sum across all accounts in a currency is always `0`.
- **Hot-lock rule & `REVERSAL` mirroring (`V2` + `V4`):**
  - `SYSTEM_FUNDING` may participate **only** in `tx_type = 'FUNDING'`, or in `tx_type = 'REVERSAL'` **only** when the entry mirrors an existing entry of `reversal_of_tx_id` (`account_id`, `currency`, `amount_minor`, opposite `direction`). Transfer and saga benchmarks pre-fund wallets beforehand and never touch `SYSTEM_FUNDING` during measured runs.
  - `ESCROW` accounts may participate **only** in `tx_type IN ('RESERVE', 'CAPTURE', 'RELEASE')` (`V4`).
  - `journal_transactions` enforces `chk_journal_tx_reversal_link_required` (`REVERSAL`/`RELEASE` require non-null `reversal_of_tx_id`; `FUNDING`/`TRANSFER`/`RESERVE`/`CAPTURE` require `NULL`). `RELEASE` may reverse only `RESERVE`, and `REVERSAL` may reverse only `FUNDING` or `TRANSFER` (`V4` rejects `REVERSAL` of `CAPTURE`; refunds are posted as new `TRANSFER`s), never an uncommitted transaction in the same SQL transaction.
  - At `COMMIT`, `verify_journal_transaction_balanced()` performs a `FULL OUTER JOIN` multiset comparison verifying that every `REVERSAL` or `RELEASE` transaction **exactly mirrors** all entries of its `reversal_of_tx_id` with flipped `DEBIT <-> CREDIT` directions and identical `(account_id, currency, amount_minor, count)`.
  - Global invariant checks (`LedgerInvariantRepository.verifyInvariants`) verify both `accounts.balance_minor == SUM(CREDIT) - SUM(DEBIT)` and `ESCROW.balance_minor == SUM(RESERVED reservation amounts)`.

### 6. Forward-Only Migrations & Column / State-Machine Hardening (`V2`)
- `V1__ledger_schema.sql` is kept immutable and hardened via `V2__harden_ledger_invariants_and_grants.sql` so existing Flyway-initialized databases upgrade cleanly without checksum mismatches.
- `ledger_app` has table-wide `UPDATE` revoked and holds column-level `UPDATE` only on `(status, balance_minor, version, updated_at)` in `accounts` and `(status, resolution_tx_id, version, updated_at)` in `ledger_reservations`.
- `BEFORE UPDATE` triggers enforce immutable identity/policy columns (`allow_overdraft`, `account_type`, `currency`, `external_id`, reservation accounts/amounts), strictly increasing `version`, zero-balance requirement before closing an account (`CLOSED` is terminal), and one-way reservation state transitions (`RESERVED -> CAPTURED | RELEASED` only).

### 3. Zero-Sum Enforcement Including the Zero-Entry Case
- `verify_journal_transaction_balanced()` is registered as a `DEFERRABLE INITIALLY DEFERRED` `CONSTRAINT TRIGGER` on **both** `journal_transactions` (`AFTER INSERT`) and `journal_entries` (`AFTER INSERT`).
- Attaching to `journal_transactions` guarantees that inserting a header row with **0 entries** still fires the deferred check at `COMMIT` and aborts (`entry_count < 2`).
- At `COMMIT`, the trigger verifies `COUNT(*) >= 2` and `SUM(DEBIT) > 0 AND SUM(DEBIT) = SUM(CREDIT)`.

### 4. Immutability Including `TRUNCATE`
- `BEFORE UPDATE OR DELETE ... FOR EACH ROW` triggers block mutation and deletion on `journal_transactions` and `journal_entries`, and `BEFORE DELETE ... FOR EACH ROW` blocks deleting `accounts` and `ledger_reservations`.
- `BEFORE TRUNCATE ... FOR EACH STATEMENT` triggers block `TRUNCATE` on `journal_transactions`, `journal_entries`, `accounts`, and `ledger_reservations`, closing the `TRUNCATE` bypass even for the table owner (`ledger_migrator`).
- Corrections are new compensating transactions with `reversal_of_tx_id UUID UNIQUE` referencing the original transaction in the same currency.

### 5. Exact Detection of Appending to Committed or Foreign Transactions (`created_xid`)
- `journal_transactions` stores `created_xid xid8 NOT NULL DEFAULT pg_current_xact_id()`, and a `BEFORE INSERT` trigger unconditionally overwrites `NEW.created_xid := pg_current_xact_id()` so callers cannot spoof it.
- `xid8` is PostgreSQL's 64-bit full transaction ID (immune to 32-bit wraparound) and `pg_current_xact_id()` returns the top-level transaction ID consistently across `SAVEPOINT` subtransactions.
- A `BEFORE INSERT` trigger on `journal_entries` loads `(created_xid, tx_type)` from `journal_transactions WHERE id = NEW.transaction_id`:
  - If `NOT FOUND` (no header, or header inserted by another uncommitted concurrent session invisible under `READ COMMITTED`), it raises SQLSTATE `23503`.
  - If `v_tx_xid <> pg_current_xact_id()` (meaning the header committed in an earlier transaction, or belongs to a different transaction), it raises SQLSTATE `23514` immediately—blocking even balanced post-commit pair appends.

## Consequences

- **Strengths:** Financial invariants hold under arbitrary SQL clients, concurrent connections, savepoints, and accidental misuse.
- **Trade-offs:**
  - Every ledger transaction must create its `journal_transactions` row and all its `journal_entries` rows inside a single SQL transaction before `COMMIT`.
  - `journal_entries` inserts perform one indexed primary-key lookup on `journal_transactions`; deferred triggers scan entries per `transaction_id` at `COMMIT` (typically 2–4 rows via `idx_journal_entries_tx`).

