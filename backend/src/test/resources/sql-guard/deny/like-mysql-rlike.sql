# dialect: MYSQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FORBIDDEN_NODE
---
SELECT a RLIKE 'x' FROM orders
