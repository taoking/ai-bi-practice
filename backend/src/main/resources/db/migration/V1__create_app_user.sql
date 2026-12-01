-- Users of the BI system (数据模型 §3.1, PRD US-01..US-05).
-- password_hash: DelegatingPasswordEncoder output with the {bcrypt} prefix (US-08), never returned by any API.
-- session_epoch: session revocation counter, +1 on disable and password reset (ADR-004 rule 7, #22).
CREATE TABLE app_user (
    id                  bigint GENERATED ALWAYS AS IDENTITY,
    username            varchar(32)  NOT NULL,
    display_name        varchar(64)  NOT NULL,
    role                varchar(16)  NOT NULL,
    enabled             boolean      NOT NULL DEFAULT true,
    password_hash       varchar(255) NOT NULL,
    password_changed_at timestamptz  NOT NULL,
    session_epoch       bigint       NOT NULL DEFAULT 0,
    version             bigint       NOT NULL DEFAULT 0,
    created_at          timestamptz  NOT NULL,
    updated_at          timestamptz  NOT NULL,
    CONSTRAINT pk_app_user PRIMARY KEY (id),
    CONSTRAINT ck_app_user_username CHECK (username ~ '^[A-Za-z0-9_.-]{3,32}$'),
    CONSTRAINT ck_app_user_display_name CHECK (length(btrim(display_name)) BETWEEN 1 AND 64),
    CONSTRAINT ck_app_user_role CHECK (role IN ('ADMIN', 'EDITOR', 'VIEWER'))
);

-- Usernames are unique ignoring case; login looks users up by lower(username).
CREATE UNIQUE INDEX uq_app_user_username_lower ON app_user (lower(username));
