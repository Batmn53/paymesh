-- Phase 2: Separate account status_version, account status entry rules, reservation expiry,
-- and exact DB-enforced reservation-to-journal binding.
-- Executed exclusively by ledger_migrator.

-- 1. Separate status_version from balance-movement version so busy accounts can be frozen without contention drift.
ALTER TABLE accounts
    ADD COLUMN status_version BIGINT NOT NULL DEFAULT 0 CHECK (status_version >= 0);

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

    IF NEW.status IS DISTINCT FROM OLD.status THEN
        NEW.status_version := OLD.status_version + 1;
    ELSIF NEW.status_version IS DISTINCT FROM OLD.status_version THEN
        RAISE EXCEPTION 'status_version on account % may only change when status changes', OLD.id
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

-- 2. Enforce account status rules on journal_entries (RELEASE/REVERSAL may credit FROZEN; never debit FROZEN; never touch CLOSED).
CREATE OR REPLACE FUNCTION enforce_entry_rules_before_insert()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    v_tx_xid          xid8;
    v_tx_type         VARCHAR(32);
    v_reversal_of_tx  UUID;
    v_account_type    VARCHAR(32);
    v_account_status  VARCHAR(16);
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

    SELECT account_type, status
      INTO v_account_type, v_account_status
      FROM accounts
     WHERE id = NEW.account_id;

    IF v_account_status = 'CLOSED' THEN
        RAISE EXCEPTION 'CLOSED account % cannot participate in journal transaction %',
            NEW.account_id, NEW.transaction_id
            USING ERRCODE = '23514';
    END IF;

    IF v_account_status = 'FROZEN' THEN
        IF NOT (NEW.direction = 'CREDIT' AND v_tx_type IN ('RELEASE', 'REVERSAL')) THEN
            RAISE EXCEPTION 'FROZEN account % only allows CREDIT entries in RELEASE or REVERSAL transactions (got % / %)',
                NEW.account_id, v_tx_type, NEW.direction
                USING ERRCODE = '23514';
        END IF;
    END IF;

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

-- 3. Validate reservation INSERT provenance and account roles.
CREATE OR REPLACE FUNCTION enforce_reservation_insert_rules()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    v_source_type VARCHAR(32);
    v_escrow_type VARCHAR(32);
    v_dest_type   VARCHAR(32);
    v_res_tx_type VARCHAR(32);
    v_res_tx_xid  xid8;
BEGIN
    IF NEW.status <> 'RESERVED' OR NEW.resolution_tx_id IS NOT NULL THEN
        RAISE EXCEPTION 'New reservation % must start in RESERVED status with NULL resolution_tx_id', NEW.id
            USING ERRCODE = '23514';
    END IF;

    SELECT account_type INTO v_source_type FROM accounts WHERE id = NEW.source_account_id;
    SELECT account_type INTO v_escrow_type FROM accounts WHERE id = NEW.escrow_account_id;
    SELECT account_type INTO v_dest_type   FROM accounts WHERE id = NEW.destination_account_id;

    IF v_escrow_type <> 'ESCROW'
       OR v_source_type NOT IN ('WALLET', 'MERCHANT')
       OR v_dest_type NOT IN ('WALLET', 'MERCHANT') THEN
        RAISE EXCEPTION 'Reservation % requires WALLET/MERCHANT source & dest and ESCROW holding account', NEW.id
            USING ERRCODE = '23514';
    END IF;

    SELECT tx_type, created_xid
      INTO v_res_tx_type, v_res_tx_xid
      FROM journal_transactions
     WHERE id = NEW.reserve_tx_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Unknown reserve_tx_id % for reservation %', NEW.reserve_tx_id, NEW.id
            USING ERRCODE = '23503';
    END IF;

    IF v_res_tx_type <> 'RESERVE' THEN
        RAISE EXCEPTION 'Reservation % reserve_tx_id must have tx_type=RESERVE, got %', NEW.id, v_res_tx_type
            USING ERRCODE = '23514';
    END IF;

    IF v_res_tx_xid <> pg_current_xact_id() THEN
        RAISE EXCEPTION 'Reservation % must be created in the same SQL transaction as reserve_tx_id %',
            NEW.id, NEW.reserve_tx_id
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_reservations_enforce_insert_rules
    BEFORE INSERT ON ledger_reservations
    FOR EACH ROW
    EXECUTE FUNCTION enforce_reservation_insert_rules();

-- 4. Harden reservation UPDATE rules: block CAPTURE after DB-time expiry and require same-xid resolution_tx_id.
CREATE OR REPLACE FUNCTION enforce_reservation_update_rules()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    v_res_tx_type VARCHAR(32);
    v_res_rev_of  UUID;
    v_res_tx_xid  xid8;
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

    IF NEW.status = 'CAPTURED' AND OLD.expires_at <= now() THEN
        RAISE EXCEPTION 'Reservation % expired at % and cannot be captured (db_now=%)',
            OLD.id, OLD.expires_at, now()
            USING ERRCODE = '23514';
    END IF;

    IF NEW.resolution_tx_id IS NULL THEN
        RAISE EXCEPTION 'Reservation % transition to % requires resolution_tx_id', OLD.id, NEW.status
            USING ERRCODE = '23514';
    END IF;

    SELECT tx_type, reversal_of_tx_id, created_xid
      INTO v_res_tx_type, v_res_rev_of, v_res_tx_xid
      FROM journal_transactions
     WHERE id = NEW.resolution_tx_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Unknown resolution_tx_id % for reservation %', NEW.resolution_tx_id, OLD.id
            USING ERRCODE = '23503';
    END IF;

    IF v_res_tx_xid <> pg_current_xact_id() THEN
        RAISE EXCEPTION 'Reservation % resolution_tx_id % must be created in the same SQL transaction',
            OLD.id, NEW.resolution_tx_id
            USING ERRCODE = '23514';
    END IF;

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

    RETURN NEW;
END;
$$;

-- 5. Deferred exact entry verification on ledger_reservations (exact 2 legs, exact accounts, exact amount_minor).
CREATE OR REPLACE FUNCTION verify_reservation_journal_binding()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    v_target_tx_id UUID;
    v_debit_acct   UUID;
    v_credit_acct  UUID;
    v_total_legs   BIGINT;
    v_match_legs   BIGINT;
BEGIN
    IF TG_OP = 'INSERT' THEN
        v_target_tx_id := NEW.reserve_tx_id;
        v_debit_acct := NEW.source_account_id;
        v_credit_acct := NEW.escrow_account_id;
    ELSIF NEW.status = 'CAPTURED' THEN
        v_target_tx_id := NEW.resolution_tx_id;
        v_debit_acct := NEW.escrow_account_id;
        v_credit_acct := NEW.destination_account_id;
    ELSIF NEW.status = 'RELEASED' THEN
        v_target_tx_id := NEW.resolution_tx_id;
        v_debit_acct := NEW.escrow_account_id;
        v_credit_acct := NEW.source_account_id;
    ELSE
        RETURN NULL;
    END IF;

    SELECT COUNT(*),
           COUNT(*) FILTER (
               WHERE currency = NEW.currency
                 AND amount_minor = NEW.amount_minor
                 AND (
                     (direction = 'DEBIT' AND account_id = v_debit_acct)
                     OR (direction = 'CREDIT' AND account_id = v_credit_acct)
                 )
           )
      INTO v_total_legs, v_match_legs
      FROM journal_entries
     WHERE transaction_id = v_target_tx_id;

    IF v_total_legs <> 2 OR v_match_legs <> 2 THEN
        RAISE EXCEPTION 'Reservation % (%) journal transaction % does not move exact amount % between expected accounts',
            NEW.id, NEW.status, v_target_tx_id, NEW.amount_minor
            USING ERRCODE = '23514';
    END IF;

    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER trg_check_reservation_binding
    AFTER INSERT OR UPDATE ON ledger_reservations
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION verify_reservation_journal_binding();

-- 6. Reject orphan RESERVE / CAPTURE / RELEASE journal transactions that have no bound ledger_reservations row.
CREATE OR REPLACE FUNCTION verify_journal_transaction_balanced()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    v_tx_id            UUID;
    v_tx_type          VARCHAR(32);
    v_reversal_of_tx   UUID;
    v_entry_count      BIGINT;
    v_debit_sum        BIGINT;
    v_credit_sum       BIGINT;
    v_mirror_diff_cnt  BIGINT;
    v_res_bound        BOOLEAN;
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

    SELECT tx_type, reversal_of_tx_id
      INTO v_tx_type, v_reversal_of_tx
      FROM journal_transactions
     WHERE id = v_tx_id;

    IF v_tx_type = 'RESERVE' THEN
        SELECT EXISTS (SELECT 1 FROM ledger_reservations WHERE reserve_tx_id = v_tx_id) INTO v_res_bound;
        IF NOT v_res_bound THEN
            RAISE EXCEPTION 'Orphan RESERVE transaction % is not linked to any ledger_reservations row', v_tx_id
                USING ERRCODE = '23514';
        END IF;
    ELSIF v_tx_type = 'CAPTURE' THEN
        SELECT EXISTS (
            SELECT 1 FROM ledger_reservations WHERE resolution_tx_id = v_tx_id AND status = 'CAPTURED'
        ) INTO v_res_bound;
        IF NOT v_res_bound THEN
            RAISE EXCEPTION 'Orphan CAPTURE transaction % is not linked to any CAPTURED ledger_reservations row', v_tx_id
                USING ERRCODE = '23514';
        END IF;
    ELSIF v_tx_type = 'RELEASE' THEN
        SELECT EXISTS (
            SELECT 1 FROM ledger_reservations WHERE resolution_tx_id = v_tx_id AND status = 'RELEASED'
        ) INTO v_res_bound;
        IF NOT v_res_bound THEN
            RAISE EXCEPTION 'Orphan RELEASE transaction % is not linked to any RELEASED ledger_reservations row', v_tx_id
                USING ERRCODE = '23514';
        END IF;
    END IF;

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

GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA public TO ledger_app;
