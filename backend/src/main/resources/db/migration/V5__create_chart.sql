-- Charts and the fields they reference (数据模型 §3.8, §3.9, PRD US-51, US-72).
-- chart: the aggregate root. chart_type, dataset_id and spec_version are denormalised from the normalised spec JSONB
-- for list queries and foreign keys; the application keeps them consistent in every write. PIE arrives in Sprint 4.
-- Deleting a referenced dataset or user is refused (ON DELETE RESTRICT, PRD US-72).
CREATE TABLE chart (
    id           bigint GENERATED ALWAYS AS IDENTITY,
    name         varchar(64)  NOT NULL,
    description  varchar(500),
    chart_type   varchar(16)  NOT NULL,
    dataset_id   bigint       NOT NULL,
    spec_version integer      NOT NULL,
    spec         jsonb        NOT NULL,
    owner_id     bigint       NOT NULL,
    version      bigint       NOT NULL DEFAULT 0,
    created_at   timestamptz  NOT NULL,
    updated_at   timestamptz  NOT NULL,
    CONSTRAINT pk_chart PRIMARY KEY (id),
    CONSTRAINT fk_chart_dataset_id FOREIGN KEY (dataset_id) REFERENCES dataset (id) ON DELETE RESTRICT,
    CONSTRAINT fk_chart_owner_id FOREIGN KEY (owner_id) REFERENCES app_user (id) ON DELETE RESTRICT,
    CONSTRAINT ck_chart_name CHECK (length(btrim(name)) BETWEEN 1 AND 64),
    CONSTRAINT ck_chart_type CHECK (chart_type IN ('TABLE', 'BAR', 'LINE', 'KPI', 'PIE')),
    CONSTRAINT ck_chart_spec_object CHECK (jsonb_typeof(spec) = 'object')
);
CREATE INDEX ix_chart_dataset_id ON chart (dataset_id);
CREATE INDEX ix_chart_owner_id ON chart (owner_id);

-- chart_field_usage: derived index table of every fieldId appearing in chart.spec (dimensions, series, measures,
-- columns, filters, sorts), rewritten in the same transaction after writing the chart root (数据模型 §1.1, §3.9).
-- Deleting a chart cascades here; deleting a referenced dataset_field is refused (ON DELETE RESTRICT).
CREATE TABLE chart_field_usage (
    chart_id bigint NOT NULL,
    field_id bigint NOT NULL,
    CONSTRAINT pk_chart_field_usage PRIMARY KEY (chart_id, field_id),
    CONSTRAINT fk_chart_field_usage_chart_id FOREIGN KEY (chart_id) REFERENCES chart (id) ON DELETE CASCADE,
    CONSTRAINT fk_chart_field_usage_field_id FOREIGN KEY (field_id) REFERENCES dataset_field (id) ON DELETE RESTRICT
);
CREATE INDEX ix_chart_field_usage_field_id ON chart_field_usage (field_id);
