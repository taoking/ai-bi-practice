# dialect: MYSQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FORBIDDEN_CLAUSE
---
SELECT * FROM orders INTO DUMPFILE '/tmp/x.bin'
