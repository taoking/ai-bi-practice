-- Who may use a datasource (数据模型 §3.2, §3.14, CR-007). Existing datasources get ALL_EDITORS from the column default,
-- which keeps their behaviour. The default stays for good: v1.3.0 does not know the column, and after a rollback to it
-- the default is what lets it create datasources.
ALTER TABLE datasource
    ADD COLUMN access_mode varchar(16) NOT NULL DEFAULT 'ALL_EDITORS',
    ADD CONSTRAINT ck_datasource_access_mode CHECK (access_mode IN ('ALL_EDITORS', 'GRANTED'));

-- granted_by_id has no foreign key on purpose, like the actor of audit_log: a grant outlives the administrator who gave
-- it and must not block deleting them.
CREATE TABLE datasource_grant (
    datasource_id   bigint      NOT NULL,
    user_id         bigint      NOT NULL,
    granted_by_id   bigint      NOT NULL,
    granted_by_name varchar(32) NOT NULL,
    granted_at      timestamptz NOT NULL,
    CONSTRAINT pk_datasource_grant PRIMARY KEY (datasource_id, user_id),
    CONSTRAINT fk_datasource_grant_datasource_id FOREIGN KEY (datasource_id) REFERENCES datasource (id) ON DELETE CASCADE,
    CONSTRAINT fk_datasource_grant_user_id FOREIGN KEY (user_id) REFERENCES app_user (id) ON DELETE CASCADE
);
CREATE INDEX ix_datasource_grant_user_id ON datasource_grant (user_id);
