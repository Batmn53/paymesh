-- Phase 1 hardening: close REVERSAL/RELEASE loopholes and restrict runtime UPDATE columns and state transitions.
-- Executed exclusively by ledger_migrator.

-- 1. Enforce exact tx_type <-> reversal_of_tx_id coupling at the row level.
ALTER TABLE journal_transactions
    ADD CONSTRAINT chk_journal_tx_reversal_link_required CHECK (
        (tx_type IN ('REVERSAL', 'RELEASE') AND reversal_of_tx_id IS NOT NULL)
        OR (tx_type IN ('FUNDING', 'TRANSFER', 'RESERVE', 'CAPTURE') AND reversal_of_tx_id IS NULL)
    );

-- 2. Stamp created_xid unconditionally and validate reversal_of_tx_id target type and visibility.
CREATE OR REPLACE FUNCTION stamp_journal_tx_xid()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    v_orig_tx_type VARCHAR(32);
    v_orig_xid     xid8;
BEGIN
    NEW.created_xid := pg_current_xact_id();

    IF NEW.reversal_of_tx_id IS NOT NULL THEN
        IF NEW.reversal_of_tx_id = NEW.id THEN
            RAISE EXCEPTION 'Journal transaction % cannot reverse itself', NEW.id
                USING ERRCODE = '23514';
        END IF;

        SELECT tx_type, created_xid
          INTO v_orig_tx_type, v_orig_xid
          FROM journal_transactions
         WHERE id = NEW.reversal_of_tx_id;

        IF NOT FOUND THEN
            RAISE EXCEPTION 'Unknown original journal_transaction for reversal: %', NEW.reversal_of_tx_id
                USING ERRCODE = '23503';
        END IF;

        IF v_orig_xid = pg_current_xact_id() THEN
            RAISE EXCEPTION 'Cannot reverse uncommitted journal_transaction % in the same SQL transaction',
                NEW.reversal_of_tx_id
                USING ERRCODE = '23514';
        END IF;

        IF NEW.tx_type = 'RELEASE' AND v_orig_tx_type <> 'RESERVE' THEN
            RAISE EXCEPTION 'RELEASE transaction % must reference a RESERVE transaction, got %',
                NEW.id, v_orig_tx_type
                USING ERRCODE = '23514';
        END IF;

        IF NEW.tx_type = 'REVERSAL' AND v_orig_tx_type NOT IN ('FUNDING', 'TRANSFER', 'CAPTURE') THEN
            RAISE EXCEPTION 'REVERSAL transaction % cannot reverse tx_type %',
                NEW.id, v_orig_tx_type
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

-- 3. Restrict SYSTEM_FUNDING entries in REVERSAL transactions to legs that mirror an entry of the original tx.
CREATE OR REPLACE FUNCTION enforce_entry_rules_before_insert()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    v_tx_xid          xid8;
    v_tx_type         VARCHAR(32);
    v_reversal_of_tx  UUID;
    v_account_type    VARCHAR(32);
    v_matches_orig    BOOLEAN;
BEGIN
    SELECT created_xid, tx_type, reversal_of_tx_id
      INTO v_tx_xid, v_tx_type, v_reversal_of_tx
      FROM journal_transactions
     WHERE id = NEW.transaction_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Unknown or uncommitted foreign journal_transaction: %', NEW.transaction_id
            USING ERRCODE = '23503';
    END IF;

    IF v_tx_xid <> pg_current_xact_id() THEN
        RAISE EXCEPTION 'Cannot append journal_entry to committed or foreign journal_transaction % (tx_xid=%, current_xid=%)',
            NEW.transaction_id, v_tx_xid, pg_current_xact_id()
            USING ERRCODE = '23514';
    END IF;

    SELECT account_type
      INTO v_account_type
      FROM accounts
     WHERE id = NEW.account_id;

    IF v_account_type = 'SYSTEM_FUNDING' THEN
        IF v_tx_type = 'FUNDING' THEN
            RETURN NEW;
        END IF;

        IF v_tx_type = 'REVERSAL' AND v_reversal_of_tx IS NOT NULL THEN
            SELECT EXISTS (
                SELECT 1
                  FROM journal_entries orig
                 WHERE orig.transaction_id = v_reversal_of_tx
                   AND orig.account_id = NEW.account_id
                   AND orig.currency = NEW.currency
                   AND orig.amount_minor = NEW.amount_minor
                   AND orig.direction <> NEW.direction
            ) INTO v_matches_orig;

            IF v_matches_orig THEN
                RETURN NEW;
            END IF;
        END IF;

        RAISE EXCEPTION 'SYSTEM_FUNDING account % may only participate in FUNDING or matching REVERSAL mirror entries, got tx_type=%',
            NEW.account_id, v_tx_type
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

-- 4. Verify double-entry balance AND exact multiset mirroring for REVERSAL/RELEASE transactions at COMMIT.
CREATE OR REPLACE FUNCTION verify_journal_transaction_balanced()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    v_tx_id            UUID;
    v_reversal_of_tx   UUID;
    v_entry_count      BIGINT;
    v_debit_sum        BIGINT;
    v_credit_sum       BIGINT;
    v_mirror_diff_cnt  BIGINT;
BEGIN
    IF TG_TABLE_NAME = 'journal_transactions' THEN
        v_tx_id := NEW.id;
    ELSE
        v_tx_id := NEW.transaction_id;
    END IF;

    SELECT COUNT(*),
           COALESCE(SUM(CASE WHEN direction = 'DEBIT' THEN amount_minor ELSE 0 END), 0)::BIGINT,
           COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount_minor ELSE 0 END), 0)::BIGINT
      INTO v_entry_count, v_debit_sum, v_credit_sum
      FROM journal_entries
     WHERE transaction_id = v_tx_id;

    IF v_entry_count < 2 THEN
        RAISE EXCEPTION 'Journal transaction % must have at least 2 entries, found %', v_tx_id, v_entry_count
            USING ERRCODE = '23514';
    END IF;

    IF v_debit_sum <= 0 OR v_debit_sum <> v_credit_sum THEN
        RAISE EXCEPTION 'Unbalanced journal transaction %: debits=%, credits=%', v_tx_id, v_debit_sum, v_credit_sum
            USING ERRCODE = '23514';
    END IF;

    SELECT reversal_of_tx_id
      INTO v_reversal_of_tx
      FROM journal_transactions
     WHERE id = v_tx_id;

    IF v_reversal_of_tx IS NOT NULL THEN
        SELECT COUNT(*)
          INTO v_mirror_diff_cnt
          FROM (
              SELECT account_id,
                     currency,
                     CASE WHEN direction = 'DEBIT' THEN 'CREDIT' ELSE 'DEBIT' END AS direction,
                     amount_minor,
                     COUNT(*) AS leg_count
                FROM journal_entries
               WHERE transaction_id = v_reversal_of_tx
               GROUP BY account_id,
                        currency,
                        CASE WHEN direction = 'DEBIT' THEN 'CREDIT' ELSE 'DEBIT' END,
                        amount_minor
          ) expected_legs
          FULL OUTER JOIN (
              SELECT account_id,
                     currency,
                     direction,
                     amount_minor,
                     COUNT(*) AS leg_count
                FROM journal_entries
               WHERE transaction_id = v_tx_id
               GROUP BY account_id, currency, direction, amount_minor
          ) actual_legs
            ON expected_legs.account_id = actual_legs.account_id
           AND expected_legs.currency = actual_legs.currency
           AND expected_legs.direction = actual_legs.direction
           AND expected_legs.amount_minor = actual_legs.amount_minor
           AND expected_legs.leg_count = actual_legs.leg_count
         WHERE expected_legs.account_id IS NULL
            OR actual_legs.account_id IS NULL;

        IF v_mirror_diff_cnt > 0 THEN
            RAISE EXCEPTION 'Reversal/release transaction % must exactly mirror all entries of % with opposite directions',
                v_tx_id, v_reversal_of_tx
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NULL;
END;
$$;

-- 5. Lock down mutable columns and monotonic state transitions on accounts and ledger_reservations.
CREATE OR REPLACE FUNCTION enforce_account_update_rules()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
       OR NEW.external_id IS DISTINCT FROM OLD.external_id
       OR NEW.currency IS DISTINCT FROM OLD.currency
       OR NEW.account_type IS DISTINCT FROM OLD.account_type
       OR NEW.allow_overdraft IS DISTINCT FROM OLD.allow_overdraft
       OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'Immutable columns on account % cannot be modified', OLD.id
            USING ERRCODE = '23514';
    END IF;

    IF OLD.status = 'CLOSED' THEN
        RAISE EXCEPTION 'CLOSED account % is terminal and cannot be modified', OLD.id
            USING ERRCODE = '23514';
    END IF;

    IF NEW.status = 'CLOSED' AND NEW.balance_minor <> 0 THEN
        RAISE EXCEPTION 'Cannot close account % with non-zero balance %', OLD.id, NEW.balance_minor
            USING ERRCODE = '23514';
    END IF;

    IF NEW.version <= OLD.version THEN
        RAISE EXCEPTION 'Account % version must strictly increase on update (% -> %)', OLD.id, OLD.version, NEW.version
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_accounts_enforce_update_rules
    BEFORE UPDATE ON accounts
    FOR EACH ROW
    EXECUTE FUNCTION enforce_account_update_rules();

CREATE OR REPLACE FUNCTION enforce_reservation_update_rules()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    v_res_tx_type VARCHAR(32);
    v_res_rev_of  UUID;
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
       OR NEW.reservation_key IS DISTINCT FROM OLD.reservation_key
       OR NEW.saga_id IS DISTINCT FROM OLD.saga_id
       OR NEW.source_account_id IS DISTINCT FROM OLD.source_account_id
       OR NEW.escrow_account_id IS DISTINCT FROM OLD.escrow_account_id
       OR NEW.destination_account_id IS DISTINCT FROM OLD.destination_account_id
       OR NEW.currency IS DISTINCT FROM OLD.currency
       OR NEW.amount_minor IS DISTINCT FROM OLD.amount_minor
       OR NEW.reserve_tx_id IS DISTINCT FROM OLD.reserve_tx_id
       OR NEW.expires_at IS DISTINCT FROM OLD.expires_at
       OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'Immutable columns on reservation % cannot be modified', OLD.id
            USING ERRCODE = '23514';
    END IF;

    IF OLD.status <> 'RESERVED' THEN
        RAISE EXCEPTION 'Reservation % in terminal status % cannot transition to %', OLD.id, OLD.status, NEW.status
            USING ERRCODE = '23514';
    END IF;

    IF NEW.status NOT IN ('CAPTURED', 'RELEASED') THEN
        RAISE EXCEPTION 'Reservation % may only transition from RESERVED to CAPTURED or RELEASED, got %',
            OLD.id, NEW.status
            USING ERRCODE = '23514';
    END IF;

    IF NEW.version <= OLD.version THEN
        RAISE EXCEPTION 'Reservation % version must strictly increase on update (% -> %)',
            OLD.id, OLD.version, NEW.version
            USING ERRCODE = '23514';
    END IF;

    IF NEW.resolution_tx_id IS NOT NULL THEN
        SELECT tx_type, reversal_of_tx_id
          INTO v_res_tx_type, v_res_rev_of
          FROM journal_transactions
         WHERE id = NEW.resolution_tx_id;

        IF NEW.status = 'CAPTURED' AND v_res_tx_type <> 'CAPTURE' THEN
            RAISE EXCEPTION 'CAPTURED reservation % must reference a CAPTURE transaction, got %',
                OLD.id, v_res_tx_type
                USING ERRCODE = '23514';
        END IF;

        IF NEW.status = 'RELEASED' AND (v_res_tx_type <> 'RELEASE' OR v_res_rev_of IS DISTINCT FROM OLD.reserve_tx_id) THEN
            RAISE EXCEPTION 'RELEASED reservation % must reference a RELEASE reversal of reserve_tx_id %',
                OLD.id, OLD.reserve_tx_id
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_reservations_enforce_update_rules
    BEFORE UPDATE ON ledger_reservations
    FOR EACH ROW
    EXECUTE FUNCTION enforce_reservation_update_rules();

-- 6. Replace table-wide UPDATE grants with strict column-level UPDATE grants for ledger_app.
REVOKE UPDATE ON accounts FROM ledger_app;
GRANT UPDATE (status, balance_minor, version, updated_at) ON accounts TO ledger_app;

REVOKE UPDATE ON ledger_reservations FROM ledger_app;
GRANT UPDATE (status, resolution_tx_id, version, updated_at) ON ledger_reservations TO ledger_app;

GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA public TO ledger_app;
