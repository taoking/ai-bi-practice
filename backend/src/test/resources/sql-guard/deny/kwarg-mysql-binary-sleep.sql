# dialect: MYSQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FORBIDDEN_NODE
---
SELECT lower(BINARY sleep(5)) FROM orders
