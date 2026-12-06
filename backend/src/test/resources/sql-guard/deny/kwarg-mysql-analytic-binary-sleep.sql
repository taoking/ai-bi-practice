# dialect: MYSQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FORBIDDEN_NODE
---
SELECT max(BINARY sleep(5)) OVER (ORDER BY id) FROM orders
