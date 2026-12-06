# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: SYSTEM_SCHEMA_FORBIDDEN
---
WITH s AS (SELECT * FROM pg_catalog.pg_settings) SELECT * FROM s
