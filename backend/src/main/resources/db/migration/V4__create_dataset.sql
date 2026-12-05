-- Datasets and their fields (数据模型 §3.6, §3.7, PRD US-30, US-31).
-- dataset: the aggregate root. kind = 'TABLE' records the source table by (schema, table), never by source_table.id,
-- which changes with every sync (数据模型 §3.4). kind = 'SQL' rows arrive with Sprint 4. Deleting a datasource or a
-- user that a dataset references is refused (ON DELETE RESTRICT, PRD US-72).
CREATE TABLE dataset (
    id            bigint GENERATED ALWAYS AS IDENTITY,
    name          varchar(64)  NOT NULL,
    description   varchar(500),
    kind          varchar(8)   NOT NULL,
    datasource_id bigint       NOT NULL,
    source_schema varchar(255),
    source_table  varchar(255),
    sql_text      text,
    owner_id      bigint       NOT NULL,
    version       bigint       NOT NULL DEFAULT 0,
    created_at    timestamptz  NOT NULL,
    updated_at    timestamptz  NOT NULL,
    CONSTRAINT pk_dataset PRIMARY KEY (id),
    CONSTRAINT fk_dataset_datasource_id FOREIGN KEY (datasource_id) REFERENCES datasource (id) ON DELETE RESTRICT,
    CONSTRAINT fk_dataset_owner_id FOREIGN KEY (owner_id) REFERENCES app_user (id) ON DELETE RESTRICT,
    CONSTRAINT ck_dataset_name CHECK (length(btrim(name)) BETWEEN 1 AND 64),
    CONSTRAINT ck_dataset_kind CHECK (
        (kind = 'TABLE' AND source_schema IS NOT NULL AND source_table IS NOT NULL AND sql_text IS NULL)
        OR (kind = 'SQL' AND sql_text IS NOT NULL AND source_schema IS NULL AND source_table IS NULL)),
    CONSTRAINT ck_dataset_sql_length CHECK (sql_text IS NULL OR char_length(sql_text) <= 20000)
);
CREATE INDEX ix_dataset_datasource_id ON dataset (datasource_id);
CREATE INDEX ix_dataset_owner_id ON dataset (owner_id);

-- dataset_field: child table of the aggregate with its own key. id is the fieldId of chart specs (PRD US-40), so
-- fields are updated row by row by primary key and never deleted and re-inserted (ADR-005 rule 4).
-- uq_dataset_field_column starts with dataset_id and doubles as the foreign key index; uq_dataset_field_dataset_id_id
-- is the target of dashboard_filter_usage's composite foreign key (数据模型 §3.12).
CREATE TABLE dataset_field (
    id                  bigint GENERATED ALWAYS AS IDENTITY,
    dataset_id          bigint       NOT NULL,
    column_name         varchar(255) NOT NULL,
    ordinal             integer      NOT NULL,
    db_type             text         NOT NULL,
    data_type           varchar(16)  NOT NULL,
    tz_aware            boolean      NOT NULL DEFAULT false,
    display_name        varchar(64)  NOT NULL,
    role                varchar(16)  NOT NULL,
    default_aggregation varchar(16),
    hidden              boolean      NOT NULL DEFAULT false,
    description         varchar(500),
    CONSTRAINT pk_dataset_field PRIMARY KEY (id),
    CONSTRAINT fk_dataset_field_dataset_id FOREIGN KEY (dataset_id) REFERENCES dataset (id) ON DELETE CASCADE,
    CONSTRAINT uq_dataset_field_column UNIQUE (dataset_id, column_name),
    CONSTRAINT uq_dataset_field_dataset_id_id UNIQUE (dataset_id, id),
    CONSTRAINT ck_dataset_field_data_type CHECK (data_type IN ('STRING', 'INTEGER', 'DECIMAL', 'DATE', 'DATETIME', 'BOOLEAN', 'UNKNOWN')),
    CONSTRAINT ck_dataset_field_display_name CHECK (length(btrim(display_name)) BETWEEN 1 AND 64),
    CONSTRAINT ck_dataset_field_role CHECK (role IN ('DIMENSION', 'MEASURE')),
    CONSTRAINT ck_dataset_field_aggregation CHECK (
        (role = 'DIMENSION' AND default_aggregation IS NULL)
        OR (role = 'MEASURE' AND default_aggregation IN ('SUM', 'AVG', 'MIN', 'MAX', 'COUNT', 'COUNT_DISTINCT'))),
    CONSTRAINT ck_dataset_field_unknown_role CHECK (data_type <> 'UNKNOWN' OR role = 'DIMENSION')
);
