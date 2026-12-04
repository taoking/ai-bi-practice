-- Metadata sync (数据模型 §3.3-§3.5, PRD US-16).
-- datasource_sync: at most one row per datasource, no row = never synced. Written by the system only: a sync never
-- changes datasource.version or updated_at (PRD §2.7). run_id is the sync round, raised by every claim; write-backs
-- only apply to their own round, so a superseded task cannot overwrite a newer one.
CREATE TABLE datasource_sync (
    datasource_id     bigint       NOT NULL,
    run_id            bigint       NOT NULL,
    status            varchar(16)  NOT NULL,
    started_at        timestamptz  NOT NULL,
    finished_at       timestamptz,
    last_succeeded_at timestamptz,
    table_count       integer,
    column_count      integer,
    truncated         boolean      NOT NULL DEFAULT false,
    error_message     varchar(1000),
    CONSTRAINT pk_datasource_sync PRIMARY KEY (datasource_id),
    CONSTRAINT fk_datasource_sync_datasource_id FOREIGN KEY (datasource_id) REFERENCES datasource (id) ON DELETE CASCADE,
    CONSTRAINT ck_datasource_sync_status CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED'))
);

-- source_table: tables and views of the last successful sync, replaced as a whole on every sync, so the IDs change
-- and nothing may reference them (datasets record schema + table name instead, 数据模型 §3.6).
CREATE TABLE source_table (
    id            bigint GENERATED ALWAYS AS IDENTITY,
    datasource_id bigint       NOT NULL,
    schema_name   varchar(255) NOT NULL,
    table_name    varchar(255) NOT NULL,
    table_type    varchar(8)   NOT NULL,
    CONSTRAINT pk_source_table PRIMARY KEY (id),
    CONSTRAINT fk_source_table_datasource_id FOREIGN KEY (datasource_id) REFERENCES datasource (id) ON DELETE CASCADE,
    CONSTRAINT ck_source_table_type CHECK (table_type IN ('TABLE', 'VIEW')),
    CONSTRAINT uq_source_table_name UNIQUE (datasource_id, schema_name, table_name)
);
CREATE INDEX ix_source_table_name_lower ON source_table (datasource_id, lower(table_name));

-- source_column: db_type is the declaration as the database shows it (PG format_type, MySQL COLUMN_TYPE); text
-- because a MySQL enum / set lists all its values. data_type and tz_aware follow 数据模型 §4.
-- uq_source_column_name starts with table_id and doubles as the foreign key index.
CREATE TABLE source_column (
    id               bigint GENERATED ALWAYS AS IDENTITY,
    table_id         bigint       NOT NULL,
    column_name      varchar(255) NOT NULL,
    ordinal_position integer      NOT NULL,
    db_type          text         NOT NULL,
    data_type        varchar(16)  NOT NULL,
    tz_aware         boolean      NOT NULL DEFAULT false,
    nullable         boolean      NOT NULL,
    CONSTRAINT pk_source_column PRIMARY KEY (id),
    CONSTRAINT fk_source_column_table_id FOREIGN KEY (table_id) REFERENCES source_table (id) ON DELETE CASCADE,
    CONSTRAINT ck_source_column_data_type CHECK (data_type IN ('STRING', 'INTEGER', 'DECIMAL', 'DATE', 'DATETIME', 'BOOLEAN', 'UNKNOWN')),
    CONSTRAINT uq_source_column_name UNIQUE (table_id, column_name)
);
