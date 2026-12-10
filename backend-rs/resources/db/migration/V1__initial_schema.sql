-- SkyBz V1: runtime settings and the audit log. Market history, orders and the ledger come in later migrations.

-- Runtime settings (budget, caps, lists, dry run...), one JSON value per key, changed from the dashboard or Discord.
CREATE TABLE settings (
    key         VARCHAR(100) PRIMARY KEY,
    value       JSONB        NOT NULL,
    updated_at  BIGINT       NOT NULL,
    updated_by  VARCHAR(100) NOT NULL
);

-- Every state-changing action: who did what, from where, and the value before and after.
CREATE TABLE audit_log (
    id          BIGSERIAL    PRIMARY KEY,
    at          BIGINT       NOT NULL,
    actor       VARCHAR(100) NOT NULL,
    source      VARCHAR(20)  NOT NULL,
    action      VARCHAR(100) NOT NULL,
    target      VARCHAR(200),
    old_value   JSONB,
    new_value   JSONB,
    ok          BOOLEAN      NOT NULL,
    message     TEXT
);
CREATE INDEX audit_log_at_idx ON audit_log (at);
