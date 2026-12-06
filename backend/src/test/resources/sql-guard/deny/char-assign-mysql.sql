# dialect: MYSQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: UNSUPPORTED_SYNTAX
---
SELECT a := 1 FROM orders
