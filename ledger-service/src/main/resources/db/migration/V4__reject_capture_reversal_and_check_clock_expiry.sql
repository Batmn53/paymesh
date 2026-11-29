-- Phase 2 hardening (V4):
-- 1. Reject REVERSAL of CAPTURE transactions (post-capture refunds are new TRANSFERs).
-- 2. Restrict ESCROW accounts strictly to RESERVE, CAPTURE, and RELEASE transactions.
-- 3. Evaluate reservation CAPTURE expiry using clock_timestamp() rather than transaction start now().
-- Executed exclusively by ledger_migrator.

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

        IF NEW.tx_type = 'REVERSAL' AND v_orig_tx_type NOT IN ('FUNDING', 'TRANSFER') THEN
            RAISE EXCEPTION 'REVERSAL transaction % may only reverse FUNDING or TRANSFER, got %',
                NEW.id, v_orig_tx_type
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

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

    IF v_account_type = 'ESCROW' AND v_tx_type NOT IN ('RESERVE', 'CAPTURE', 'RELEASE') THEN
        RAISE EXCEPTION 'ESCROW account % may only participate in RESERVE, CAPTURE, or RELEASE transactions, got %',
            NEW.account_id, v_tx_type
            USING ERRCODE = '23514';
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

    IF NEW.status = 'CAPTURED' AND OLD.expires_at <= clock_timestamp() THEN
        RAISE EXCEPTION 'Reservation % expired at % and cannot be captured (db_clock=%)',
            OLD.id, OLD.expires_at, clock_timestamp()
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

GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA public TO ledger_app;
