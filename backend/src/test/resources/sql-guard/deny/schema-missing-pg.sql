# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: TABLE_SCHEMA_REQUIRED
---
SELECT * FROM orders
