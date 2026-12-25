-- Cell-level reports (数据模型 §3.15, CR-008). Only new empty tables: no existing row changes.
-- report: the aggregate root, template is the normalized ReportTemplate of openapi.yaml. visibility has no default: the
-- program names it, and further values only rebuild ck_report_visibility.
-- report_dataset and report_field_usage: what the template uses, rewritten with every save. They refuse deleting a
-- dataset or field in use (ON DELETE RESTRICT, PRD US-72); the composite foreign key ties a field to its dataset.
CREATE TABLE report (
    id               bigint GENERATED ALWAYS AS IDENTITY,
    name             varchar(64)  NOT NULL,
    description      varchar(500),
    visibility       varchar(16)  NOT NULL,
    template_version integer      NOT NULL,
    template         jsonb        NOT NULL,
    owner_id         bigint       NOT NULL,
    version          bigint       NOT NULL DEFAULT 0,
    created_at       timestamptz  NOT NULL,
    updated_at       timestamptz  NOT NULL,
    CONSTRAINT pk_report PRIMARY KEY (id),
    CONSTRAINT fk_report_owner_id FOREIGN KEY (owner_id) REFERENCES app_user (id) ON DELETE RESTRICT,
    CONSTRAINT ck_report_name CHECK (length(btrim(name)) BETWEEN 1 AND 64),
    CONSTRAINT ck_report_visibility CHECK (visibility IN ('UNPUBLISHED', 'ALL_USERS')),
    CONSTRAINT ck_report_template_object CHECK (jsonb_typeof(template) = 'object')
);
CREATE INDEX ix_report_owner_id ON report (owner_id);

CREATE TABLE report_dataset (
    report_id  bigint NOT NULL,
    dataset_id bigint NOT NULL,
    CONSTRAINT pk_report_dataset PRIMARY KEY (report_id, dataset_id),
    CONSTRAINT fk_report_dataset_report_id FOREIGN KEY (report_id) REFERENCES report (id) ON DELETE CASCADE,
    CONSTRAINT fk_report_dataset_dataset_id FOREIGN KEY (dataset_id) REFERENCES dataset (id) ON DELETE RESTRICT
);
CREATE INDEX ix_report_dataset_dataset_id ON report_dataset (dataset_id);

CREATE TABLE report_field_usage (
    report_id  bigint NOT NULL,
    dataset_id bigint NOT NULL,
    field_id   bigint NOT NULL,
    CONSTRAINT pk_report_field_usage PRIMARY KEY (report_id, field_id),
    CONSTRAINT fk_report_field_usage_report_id FOREIGN KEY (report_id) REFERENCES report (id) ON DELETE CASCADE,
    CONSTRAINT fk_report_field_usage_field FOREIGN KEY (dataset_id, field_id) REFERENCES dataset_field (dataset_id, id) ON DELETE RESTRICT
);
CREATE INDEX ix_report_field_usage_field ON report_field_usage (dataset_id, field_id);
CREATE INDEX ix_report_field_usage_field_id ON report_field_usage (field_id);
