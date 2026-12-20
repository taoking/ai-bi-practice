ALTER TABLE datasource DROP CONSTRAINT ck_datasource_type;
ALTER TABLE datasource ADD CONSTRAINT ck_datasource_type
    CHECK (type IN ('POSTGRESQL', 'MYSQL', 'MARIADB'));
