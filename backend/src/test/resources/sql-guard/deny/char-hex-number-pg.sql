# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: UNSUPPORTED_SYNTAX
---
SELECT 0x1F
