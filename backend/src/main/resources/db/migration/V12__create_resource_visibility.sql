-- Keep pre-v2 charts and dashboards open, including inserts by a rolled-back v1.4 application.
ALTER TABLE chart
    ADD COLUMN visibility varchar(16) NOT NULL DEFAULT 'ALL_USERS',
    ADD CONSTRAINT ck_chart_visibility CHECK (visibility IN ('ALL_USERS', 'SPECIFIC_USERS'));

ALTER TABLE dashboard
    ADD COLUMN visibility varchar(16) NOT NULL DEFAULT 'ALL_USERS',
    ADD CONSTRAINT ck_dashboard_visibility CHECK (visibility IN ('ALL_USERS', 'SPECIFIC_USERS'));

ALTER TABLE report DROP CONSTRAINT ck_report_visibility;
ALTER TABLE report ADD CONSTRAINT ck_report_visibility
    CHECK (visibility IN ('UNPUBLISHED', 'ALL_USERS', 'SPECIFIC_USERS'));

-- The grantor is a snapshot. Only the resource and grantee own the membership.
CREATE TABLE chart_visibility_user (
    chart_id        bigint      NOT NULL,
    user_id         bigint      NOT NULL,
    granted_by_id   bigint      NOT NULL,
    granted_by_name varchar(32) NOT NULL,
    granted_at      timestamptz NOT NULL,
    CONSTRAINT pk_chart_visibility_user PRIMARY KEY (chart_id, user_id),
    CONSTRAINT fk_chart_visibility_user_chart_id FOREIGN KEY (chart_id) REFERENCES chart (id) ON DELETE CASCADE,
    CONSTRAINT fk_chart_visibility_user_user_id FOREIGN KEY (user_id) REFERENCES app_user (id) ON DELETE CASCADE
);
CREATE INDEX ix_chart_visibility_user_user_id ON chart_visibility_user (user_id);

CREATE TABLE dashboard_visibility_user (
    dashboard_id    bigint      NOT NULL,
    user_id         bigint      NOT NULL,
    granted_by_id   bigint      NOT NULL,
    granted_by_name varchar(32) NOT NULL,
    granted_at      timestamptz NOT NULL,
    CONSTRAINT pk_dashboard_visibility_user PRIMARY KEY (dashboard_id, user_id),
    CONSTRAINT fk_dashboard_visibility_user_dashboard_id FOREIGN KEY (dashboard_id) REFERENCES dashboard (id) ON DELETE CASCADE,
    CONSTRAINT fk_dashboard_visibility_user_user_id FOREIGN KEY (user_id) REFERENCES app_user (id) ON DELETE CASCADE
);
CREATE INDEX ix_dashboard_visibility_user_user_id ON dashboard_visibility_user (user_id);

CREATE TABLE report_visibility_user (
    report_id       bigint      NOT NULL,
    user_id         bigint      NOT NULL,
    granted_by_id   bigint      NOT NULL,
    granted_by_name varchar(32) NOT NULL,
    granted_at      timestamptz NOT NULL,
    CONSTRAINT pk_report_visibility_user PRIMARY KEY (report_id, user_id),
    CONSTRAINT fk_report_visibility_user_report_id FOREIGN KEY (report_id) REFERENCES report (id) ON DELETE CASCADE,
    CONSTRAINT fk_report_visibility_user_user_id FOREIGN KEY (user_id) REFERENCES app_user (id) ON DELETE CASCADE
);
CREATE INDEX ix_report_visibility_user_user_id ON report_visibility_user (user_id);
