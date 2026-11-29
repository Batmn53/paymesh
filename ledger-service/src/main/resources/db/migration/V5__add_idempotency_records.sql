-- Phase 3: PostgreSQL-authoritative idempotency records and instance metadata.
-- V1-V4 remain untouched; all runtime DML runs as non-owner role ledger_app.

CREATE TABLE ledger_instance_metadata (
    id          SMALLINT PRIMARY KEY CHECK (id = 1),
    instance_id UUID        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

INSERT INTO ledger_instance_metadata (id, instance_id)
VALUES (1, gen_random_uuid());

CREATE TRIGGER trg_ledger_instance_metadata_immutable
    BEFORE UPDATE OR DELETE ON ledger_instance_metadata
    FOR EACH ROW
    EXECUTE FUNCTION prevent_ledger_mutation();

CREATE TRIGGER trg_ledger_instance_metadata_no_truncate
    BEFORE TRUNCATE ON ledger_instance_metadata
    FOR EACH STATEMENT
    EXECUTE FUNCTION prevent_ledger_mutation();

CREATE TABLE idempotency_records (
    caller_id       VARCHAR(128) NOT NULL CHECK (btrim(caller_id) <> ''),
    operation       VARCHAR(64)  NOT NULL CHECK (btrim(operation) <> ''),
    idempotency_key VARCHAR(128) NOT NULL CHECK (btrim(idempotency_key) <> ''),
    request_hash    CHAR(64)     NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    response_status SMALLINT     NOT NULL CHECK (response_status BETWEEN 200 AND 499),
    location_header VARCHAR(255),
    response_body   TEXT         NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT clock_timestamp(),
    expires_at      TIMESTAMPTZ  NOT NULL,
    CONSTRAINT pk_idempotency_records PRIMARY KEY (caller_id, operation, idempotency_key),
    CONSTRAINT chk_idempotency_expiry_after_created CHECK (expires_at > created_at)
);

CREATE INDEX idx_idempotency_records_expires_at
    ON idempotency_records (expires_at);

CREATE OR REPLACE FUNCTION enforce_idempotency_record_lifecycle()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        RAISE EXCEPTION 'Operation UPDATE is forbidden on immutable idempotency_records'
            USING ERRCODE = '23514';
    END IF;

    IF TG_OP = 'DELETE' AND OLD.expires_at > clock_timestamp() THEN
        RAISE EXCEPTION 'Cannot DELETE unexpired idempotency record (expires_at=%, now=%)',
            OLD.expires_at, clock_timestamp()
            USING ERRCODE = '23514';
    END IF;

    RETURN OLD;
END;
$$;

CREATE TRIGGER trg_idempotency_records_lifecycle
    BEFORE UPDATE OR DELETE ON idempotency_records
    FOR EACH ROW
    EXECUTE FUNCTION enforce_idempotency_record_lifecycle();

CREATE TRIGGER trg_idempotency_records_no_truncate
    BEFORE TRUNCATE ON idempotency_records
    FOR EACH STATEMENT
    EXECUTE FUNCTION prevent_ledger_mutation();

REVOKE ALL ON ledger_instance_metadata FROM PUBLIC;
REVOKE ALL ON idempotency_records FROM PUBLIC;

GRANT SELECT ON ledger_instance_metadata TO ledger_app;
GRANT SELECT, INSERT, DELETE ON idempotency_records TO ledger_app;
