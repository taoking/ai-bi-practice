# dialect: MYSQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FUNCTION_NOT_ALLOWED
# function: sleep
---
SELECT group_concat(name ORDER BY sleep(1)) FROM orders
