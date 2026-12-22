-- Audit log (数据模型 §3.13, CR-005). Only a new empty table: no existing table is locked or changed, and past operations
-- are not backfilled. Insert and expiry only, so there is no version or updated_at column.
-- No foreign keys on purpose: rows outlive the users and resources they name, and must not block deleting them.
-- ck_audit_log_action checks the format only, target_type is not checked: the Java enums hold the values, so a new
-- action needs no migration.
CREATE TABLE audit_log (
    id             bigint GENERATED ALWAYS AS IDENTITY,
    occurred_at    timestamptz NOT NULL,
    action         varchar(40) NOT NULL,
    actor_type     varchar(16) NOT NULL,
    actor_id       bigint,
    actor_username varchar(32),
    actor_role     varchar(16),
    target_type    varchar(16),
    target_id      bigint,
    target_name    varchar(64),
    client_ip      varchar(64),
    request_id     varchar(64),
    details        jsonb       NOT NULL,
    CONSTRAINT pk_audit_log PRIMARY KEY (id),
    CONSTRAINT ck_audit_log_action CHECK (action ~ '^[A-Z][A-Z_]{2,39}$'),
    CONSTRAINT ck_audit_log_actor_type CHECK (actor_type IN ('USER', 'SYSTEM', 'ANONYMOUS')),
    CONSTRAINT ck_audit_log_actor CHECK ((actor_type = 'USER') = (actor_id IS NOT NULL)),
    CONSTRAINT ck_audit_log_target CHECK (num_nulls(target_type, target_id, target_name) IN (0, 3))
);
CREATE INDEX ix_audit_log_occurred_at ON audit_log (occurred_at);
CREATE INDEX ix_audit_log_target ON audit_log (target_type, target_id);
