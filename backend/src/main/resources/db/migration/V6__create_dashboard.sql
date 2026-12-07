-- Dashboards, their placed charts, and their filter field bindings (数据模型 §3.10～§3.12, PRD US-60～US-63, US-72).
-- dashboard: the aggregate root. layout and filters are stored as JSONB arrays (数据模型 §5.2, §5.3).
-- Deleting a user who owns a dashboard is refused (ON DELETE RESTRICT, PRD US-05, US-72).
CREATE TABLE dashboard (
    id          bigint GENERATED ALWAYS AS IDENTITY,
    name        varchar(64)  NOT NULL,
    description varchar(500),
    layout      jsonb        NOT NULL DEFAULT '[]'::jsonb,
    filters     jsonb        NOT NULL DEFAULT '[]'::jsonb,
    owner_id    bigint       NOT NULL,
    version     bigint       NOT NULL DEFAULT 0,
    created_at  timestamptz  NOT NULL,
    updated_at  timestamptz  NOT NULL,
    CONSTRAINT pk_dashboard PRIMARY KEY (id),
    CONSTRAINT fk_dashboard_owner_id FOREIGN KEY (owner_id) REFERENCES app_user (id) ON DELETE RESTRICT,
    CONSTRAINT ck_dashboard_name CHECK (length(btrim(name)) BETWEEN 1 AND 64),
    CONSTRAINT ck_dashboard_layout_array CHECK (jsonb_typeof(layout) = 'array'),
    CONSTRAINT ck_dashboard_filters_array CHECK (jsonb_typeof(filters) = 'array')
);
CREATE INDEX ix_dashboard_owner_id ON dashboard (owner_id);

-- dashboard_chart: derived index table of chartIds in dashboard.layout, rewritten in the same transaction after
-- writing the dashboard root (数据模型 §1.1, §3.11). Deleting a dashboard cascades here; deleting a chart placed on
-- any dashboard is refused (ON DELETE RESTRICT).
CREATE TABLE dashboard_chart (
    dashboard_id bigint NOT NULL,
    chart_id     bigint NOT NULL,
    CONSTRAINT pk_dashboard_chart PRIMARY KEY (dashboard_id, chart_id),
    CONSTRAINT fk_dashboard_chart_dashboard_id FOREIGN KEY (dashboard_id) REFERENCES dashboard (id) ON DELETE CASCADE,
    CONSTRAINT fk_dashboard_chart_chart_id FOREIGN KEY (chart_id) REFERENCES chart (id) ON DELETE RESTRICT
);
CREATE INDEX ix_dashboard_chart_chart_id ON dashboard_chart (chart_id);

-- dashboard_filter_usage: derived index table of (id, datasetId, fieldId) in dashboard.filters, rewritten in the same
-- transaction after writing the dashboard root (数据模型 §1.1, §3.12). The composite foreign key guarantees the bound
-- field belongs to the bound dataset. ix_dashboard_filter_usage_field leads with dataset_id and doubles as the index
-- for fk_dashboard_filter_usage_dataset_id (#19).
CREATE TABLE dashboard_filter_usage (
    dashboard_id bigint      NOT NULL,
    filter_id    varchar(64) NOT NULL,
    dataset_id   bigint      NOT NULL,
    field_id     bigint      NOT NULL,
    CONSTRAINT pk_dashboard_filter_usage PRIMARY KEY (dashboard_id, filter_id),
    CONSTRAINT fk_dashboard_filter_usage_dashboard_id FOREIGN KEY (dashboard_id) REFERENCES dashboard (id) ON DELETE CASCADE,
    CONSTRAINT fk_dashboard_filter_usage_dataset_id FOREIGN KEY (dataset_id) REFERENCES dataset (id) ON DELETE RESTRICT,
    CONSTRAINT fk_dashboard_filter_usage_field FOREIGN KEY (dataset_id, field_id) REFERENCES dataset_field (dataset_id, id) ON DELETE RESTRICT
);
CREATE INDEX ix_dashboard_filter_usage_field ON dashboard_filter_usage (dataset_id, field_id);
CREATE INDEX ix_dashboard_filter_usage_field_id ON dashboard_filter_usage (field_id);
