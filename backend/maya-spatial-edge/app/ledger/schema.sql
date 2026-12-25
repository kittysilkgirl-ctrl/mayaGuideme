-- Abby Reef Append-Only Audit Ledger DDL (PostgreSQL Reference Schema, DEC-016)
-- Enforces strict least-privilege roles:
--   * abby_writer   : INSERT-only on abby_audit_ledger (no SELECT/UPDATE/DELETE/TRUNCATE)
--   * abby_operator : SELECT-only on abby_audit_ledger (no INSERT/UPDATE/DELETE/TRUNCATE)
-- Plus database-level trigger blocking UPDATE/DELETE even for privileged maintenance roles.

CREATE TABLE IF NOT EXISTS abby_audit_ledger (
    seq            BIGSERIAL PRIMARY KEY,
    event_id       TEXT        NOT NULL UNIQUE,
    correlation_id TEXT        NOT NULL,
    event_type     TEXT        NOT NULL CHECK (
        event_type IN ('REQUEST_RECEIVED', 'SUBQUERY_RESULT', 'REQUEST_COMPLETED')
    ),
    timestamp_utc  TIMESTAMPTZ NOT NULL,
    payload_json   JSONB       NOT NULL,
    prev_hash      CHAR(64)    NOT NULL,
    entry_hash     CHAR(64)    NOT NULL UNIQUE,
    writer_role    TEXT        NOT NULL DEFAULT 'abby_writer' CHECK (writer_role = 'abby_writer')
);

CREATE INDEX IF NOT EXISTS idx_abby_audit_ledger_correlation
    ON abby_audit_ledger (correlation_id, seq);

CREATE OR REPLACE FUNCTION abby_forbid_ledger_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'APPEND_ONLY_VIOLATION: % is forbidden on abby_audit_ledger', TG_OP;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_abby_audit_ledger_no_update ON abby_audit_ledger;
CREATE TRIGGER trg_abby_audit_ledger_no_update
    BEFORE UPDATE ON abby_audit_ledger
    FOR EACH ROW EXECUTE FUNCTION abby_forbid_ledger_mutation();

DROP TRIGGER IF EXISTS trg_abby_audit_ledger_no_delete ON abby_audit_ledger;
CREATE TRIGGER trg_abby_audit_ledger_no_delete
    BEFORE DELETE ON abby_audit_ledger
    FOR EACH ROW EXECUTE FUNCTION abby_forbid_ledger_mutation();

-- Role privilege grants (apply during database bootstrap):
-- CREATE ROLE abby_writer NOLOGIN;
-- REVOKE ALL ON TABLE abby_audit_ledger FROM abby_writer;
-- GRANT INSERT ON TABLE abby_audit_ledger TO abby_writer;
-- GRANT USAGE, SELECT ON SEQUENCE abby_audit_ledger_seq_seq TO abby_writer;
--
-- CREATE ROLE abby_operator NOLOGIN;
-- REVOKE ALL ON TABLE abby_audit_ledger FROM abby_operator;
-- GRANT SELECT ON TABLE abby_audit_ledger TO abby_operator;
