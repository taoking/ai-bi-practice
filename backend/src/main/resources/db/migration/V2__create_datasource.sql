-- Datasources (数据模型 §3.2, PRD US-10..US-14).
-- password_ciphertext: "v1:" + Base64(nonce || ciphertext || tag), AES-256-GCM (架构 §2.9); never returned or logged.
-- privilege_*: result of the last read-only check; SUPERUSER is refused before saving, so the CHECK leaves it out.
-- write_risk_ack_*: who acknowledged a WRITABLE / UNKNOWN account and when (US-12); the name is a snapshot.
CREATE TABLE datasource (
    id                      bigint GENERATED ALWAYS AS IDENTITY,
    name                    varchar(64)  NOT NULL,
    type                    varchar(16)  NOT NULL,
    host                    varchar(253) NOT NULL,
    port                    integer      NOT NULL,
    database_name           varchar(64)  NOT NULL,
    username                varchar(64)  NOT NULL,
    password_ciphertext     text         NOT NULL,
    timezone                varchar(64)  NOT NULL DEFAULT 'UTC',
    description             varchar(500),
    server_version          varchar(128),
    privilege_level         varchar(16)  NOT NULL,
    privilege_findings      jsonb        NOT NULL DEFAULT '[]'::jsonb,
    privilege_checked_at    timestamptz  NOT NULL,
    write_risk_ack_by       bigint,
    write_risk_ack_by_name  varchar(64),
    write_risk_ack_at       timestamptz,
    owner_id                bigint       NOT NULL,
    version                 bigint       NOT NULL DEFAULT 0,
    created_at              timestamptz  NOT NULL,
    updated_at              timestamptz  NOT NULL,
    CONSTRAINT pk_datasource PRIMARY KEY (id),
    CONSTRAINT fk_datasource_owner_id FOREIGN KEY (owner_id) REFERENCES app_user (id) ON DELETE RESTRICT,
    CONSTRAINT fk_datasource_write_risk_ack_by FOREIGN KEY (write_risk_ack_by) REFERENCES app_user (id) ON DELETE SET NULL,
    CONSTRAINT ck_datasource_name CHECK (length(btrim(name)) BETWEEN 1 AND 64),
    CONSTRAINT ck_datasource_type CHECK (type IN ('POSTGRESQL', 'MYSQL')),
    CONSTRAINT ck_datasource_host CHECK (host ~ '^[A-Za-z0-9.-]{1,253}$'),
    CONSTRAINT ck_datasource_port CHECK (port BETWEEN 1 AND 65535),
    CONSTRAINT ck_datasource_database_name CHECK (database_name ~ '^[A-Za-z0-9_$-]{1,64}$'),
    CONSTRAINT ck_datasource_username CHECK (username ~ '^[A-Za-z0-9_$-]{1,64}$'),
    CONSTRAINT ck_datasource_privilege_level CHECK (privilege_level IN ('READ_ONLY', 'WRITABLE', 'UNKNOWN')),
    CONSTRAINT ck_datasource_write_risk_ack CHECK (
        (privilege_level = 'READ_ONLY' AND write_risk_ack_at IS NULL)
        OR (privilege_level IN ('WRITABLE', 'UNKNOWN') AND write_risk_ack_at IS NOT NULL))
);

-- Names are unique ignoring case (PRD §2.8); the exception handling relies on this index name.
CREATE UNIQUE INDEX uq_datasource_name_lower ON datasource (lower(name));
CREATE INDEX ix_datasource_owner_id ON datasource (owner_id);
CREATE INDEX ix_datasource_write_risk_ack_by ON datasource (write_risk_ack_by);
