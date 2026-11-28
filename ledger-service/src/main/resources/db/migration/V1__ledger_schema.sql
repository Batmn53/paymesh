-- Phase 1: Double-entry ledger schema, reservation model, database-level invariants, and role grants.
-- Executed exclusively by the privileged schema owner role (ledger_migrator).

CREATE TABLE accounts (
    id              UUID         PRIMARY KEY,
    external_id     VARCHAR(128) NOT NULL UNIQUE,
    currency        CHAR(3)      NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    account_type    VARCHAR(32)  NOT NULL CHECK (account_type IN ('WALLET', 'MERCHANT', 'ESCROW', 'SYSTEM_FUNDING')),
    status          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'FROZEN', 'CLOSED')),
    allow_overdraft BOOLEAN      NOT NULL DEFAULT FALSE,
    balance_minor   BIGINT       NOT NULL DEFAULT 0,
    version         BIGINT       NOT NULL DEFAULT 0 CHECK (version >= 0),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_accounts_id_currency UNIQUE (id, currency),
    CONSTRAINT chk_accounts_no_unauthorized_overdraft CHECK (allow_overdraft OR balance_minor >= 0),
    CONSTRAINT chk_accounts_system_funding_overdraft CHECK (
        (account_type = 'SYSTEM_FUNDING' AND allow_overdraft = TRUE)
        OR account_type <> 'SYSTEM_FUNDING'
    ),
    CONSTRAINT chk_accounts_escrow_no_overdraft CHECK (
        account_type <> 'ESCROW' OR allow_overdraft = FALSE
    )
);

CREATE TABLE journal_transactions (
    id                UUID         PRIMARY KEY,
    currency          CHAR(3)      NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    tx_type           VARCHAR(32)  NOT NULL CHECK (tx_type IN ('FUNDING', 'TRANSFER', 'RESERVE', 'CAPTURE', 'RELEASE', 'REVERSAL')),
    reference_id      VARCHAR(128) NOT NULL,
    description       VARCHAR(255),
    reversal_of_tx_id UUID         UNIQUE,
    created_xid       xid8         NOT NULL DEFAULT pg_current_xact_id(),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_journal_tx_id_currency UNIQUE (id, currency),
    CONSTRAINT fk_journal_tx_reversal_currency FOREIGN KEY (reversal_of_tx_id, currency)
        REFERENCES journal_transactions (id, currency),
    CONSTRAINT chk_journal_tx_not_self_reversal CHECK (
        reversal_of_tx_id IS NULL OR reversal_of_tx_id <> id
    )
);

CREATE TABLE journal_entries (
    id             UUID        PRIMARY KEY,
    transaction_id UUID        NOT NULL,
    account_id     UUID        NOT NULL,
    currency       CHAR(3)     NOT NULL,
    direction      VARCHAR(6)  NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount_minor   BIGINT      NOT NULL CHECK (amount_minor > 0),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_journal_entries_tx_currency FOREIGN KEY (transaction_id, currency)
        REFERENCES journal_transactions (id, currency),
    CONSTRAINT fk_journal_entries_account_currency FOREIGN KEY (account_id, currency)
        REFERENCES accounts (id, currency)
);

CREATE INDEX idx_journal_entries_tx ON journal_entries (transaction_id);
CREATE INDEX idx_journal_entries_account_created ON journal_entries (account_id, created_at);

CREATE TABLE ledger_reservations (
    id                     UUID         PRIMARY KEY,
    reservation_key        VARCHAR(128) NOT NULL UNIQUE,
    saga_id                VARCHAR(128) NOT NULL,
    source_account_id      UUID         NOT NULL,
    escrow_account_id      UUID         NOT NULL,
    destination_account_id UUID         NOT NULL,
    currency               CHAR(3)      NOT NULL,
    amount_minor           BIGINT       NOT NULL CHECK (amount_minor > 0),
    status                 VARCHAR(16)  NOT NULL CHECK (status IN ('RESERVED', 'CAPTURED', 'RELEASED')),
    reserve_tx_id          UUID         NOT NULL UNIQUE,
    resolution_tx_id       UUID         UNIQUE,
    expires_at             TIMESTAMPTZ  NOT NULL,
    version                BIGINT       NOT NULL DEFAULT 0 CHECK (version >= 0),
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT fk_res_source_currency FOREIGN KEY (source_account_id, currency)
        REFERENCES accounts (id, currency),
    CONSTRAINT fk_res_escrow_currency FOREIGN KEY (escrow_account_id, currency)
        REFERENCES accounts (id, currency),
    CONSTRAINT fk_res_dest_currency FOREIGN KEY (destination_account_id, currency)
        REFERENCES accounts (id, currency),
    CONSTRAINT fk_res_reserve_tx_currency FOREIGN KEY (reserve_tx_id, currency)
        REFERENCES journal_transactions (id, currency),
    CONSTRAINT fk_res_resolution_tx_currency FOREIGN KEY (resolution_tx_id, currency)
        REFERENCES journal_transactions (id, currency),
    CONSTRAINT chk_res_distinct_accounts CHECK (
        source_account_id <> escrow_account_id
        AND destination_account_id <> escrow_account_id
        AND source_account_id <> destination_account_id
    ),
    CONSTRAINT chk_res_resolution_consistency CHECK (
        (status = 'RESERVED' AND resolution_tx_id IS NULL)
        OR (status IN ('CAPTURED', 'RELEASED') AND resolution_tx_id IS NOT NULL AND resolution_tx_id <> reserve_tx_id)
    )
);

CREATE INDEX idx_ledger_reservations_pending_expiry
    ON ledger_reservations (status, expires_at)
    WHERE status = 'RESERVED';

-- 1. Stamp created_xid unconditionally so callers cannot spoof transaction provenance.
CREATE OR REPLACE FUNCTION stamp_journal_tx_xid()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    NEW.created_xid := pg_current_xact_id();
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_stamp_journal_tx_xid
    BEFORE INSERT ON journal_transactions
    FOR EACH ROW
    EXECUTE FUNCTION stamp_journal_tx_xid();

-- 2. Prevent appending entries to committed/foreign transactions and restrict SYSTEM_FUNDING usage.
CREATE OR REPLACE FUNCTION enforce_entry_rules_before_insert()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    v_tx_xid       xid8;
    v_tx_type      VARCHAR(32);
    v_account_type VARCHAR(32);
BEGIN
    SELECT created_xid, tx_type
      INTO v_tx_xid, v_tx_type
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

    IF v_account_type = 'SYSTEM_FUNDING' AND v_tx_type NOT IN ('FUNDING', 'REVERSAL') THEN
        RAISE EXCEPTION 'SYSTEM_FUNDING account % may only participate in FUNDING or REVERSAL transactions, got %',
            NEW.account_id, v_tx_type
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_enforce_entry_rules_before_insert
    BEFORE INSERT ON journal_entries
    FOR EACH ROW
    EXECUTE FUNCTION enforce_entry_rules_before_insert();

-- 3. Immutability: block UPDATE/DELETE on journal tables, DELETE on accounts/reservations, and TRUNCATE on all ledger tables.
CREATE OR REPLACE FUNCTION prevent_ledger_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'Operation % is forbidden on immutable ledger table %', TG_OP, TG_TABLE_NAME
        USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER trg_journal_tx_immutable
    BEFORE UPDATE OR DELETE ON journal_transactions
    FOR EACH ROW
    EXECUTE FUNCTION prevent_ledger_mutation();

CREATE TRIGGER trg_journal_entries_immutable
    BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW
    EXECUTE FUNCTION prevent_ledger_mutation();

CREATE TRIGGER trg_accounts_no_delete
    BEFORE DELETE ON accounts
    FOR EACH ROW
    EXECUTE FUNCTION prevent_ledger_mutation();

CREATE TRIGGER trg_reservations_no_delete
    BEFORE DELETE ON ledger_reservations
    FOR EACH ROW
    EXECUTE FUNCTION prevent_ledger_mutation();

CREATE TRIGGER trg_journal_tx_no_truncate
    BEFORE TRUNCATE ON journal_transactions
    FOR EACH STATEMENT
    EXECUTE FUNCTION prevent_ledger_mutation();

CREATE TRIGGER trg_journal_entries_no_truncate
    BEFORE TRUNCATE ON journal_entries
    FOR EACH STATEMENT
    EXECUTE FUNCTION prevent_ledger_mutation();

CREATE TRIGGER trg_accounts_no_truncate
    BEFORE TRUNCATE ON accounts
    FOR EACH STATEMENT
    EXECUTE FUNCTION prevent_ledger_mutation();

CREATE TRIGGER trg_reservations_no_truncate
    BEFORE TRUNCATE ON ledger_reservations
    FOR EACH STATEMENT
    EXECUTE FUNCTION prevent_ledger_mutation();

-- 4. Deferred double-entry balance check attached to BOTH journal_transactions and journal_entries.
-- Attaching to journal_transactions guarantees that a transaction with zero entries still fails at COMMIT.
CREATE OR REPLACE FUNCTION verify_journal_transaction_balanced()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    v_tx_id       UUID;
    v_entry_count BIGINT;
    v_debit_sum   BIGINT;
    v_credit_sum  BIGINT;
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

    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER trg_check_tx_balanced_on_tx
    AFTER INSERT ON journal_transactions
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION verify_journal_transaction_balanced();

CREATE CONSTRAINT TRIGGER trg_check_tx_balanced_on_entry
    AFTER INSERT ON journal_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION verify_journal_transaction_balanced();

-- 5. Least-privilege runtime grants for ledger_app (non-owner, zero DELETE/TRUNCATE/DDL privileges).
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM PUBLIC;
REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM PUBLIC;

GRANT SELECT, INSERT, UPDATE ON accounts TO ledger_app;
GRANT SELECT, INSERT ON journal_transactions TO ledger_app;
GRANT SELECT, INSERT ON journal_entries TO ledger_app;
GRANT SELECT, INSERT, UPDATE ON ledger_reservations TO ledger_app;
GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA public TO ledger_app;

