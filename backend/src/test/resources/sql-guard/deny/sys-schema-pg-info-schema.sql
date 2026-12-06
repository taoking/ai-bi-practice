# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: SYSTEM_SCHEMA_FORBIDDEN
---
SELECT * FROM information_schema.tables
