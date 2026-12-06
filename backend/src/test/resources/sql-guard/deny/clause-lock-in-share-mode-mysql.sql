# dialect: MYSQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FORBIDDEN_CLAUSE
---
SELECT * FROM orders LOCK IN SHARE MODE
