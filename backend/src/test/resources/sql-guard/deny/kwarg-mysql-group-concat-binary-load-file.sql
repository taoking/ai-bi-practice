# dialect: MYSQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FORBIDDEN_NODE
---
SELECT group_concat(DISTINCT BINARY load_file('/etc/passwd')) FROM orders
