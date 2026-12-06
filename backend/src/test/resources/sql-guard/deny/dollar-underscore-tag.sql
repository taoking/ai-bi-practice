# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: UNSUPPORTED_SYNTAX
---
SELECT $_1$x$_1$
