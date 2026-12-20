# dialect: MARIADB
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FUNCTION_NOT_ALLOWED
# function: lower
---
SELECT `sample`.`lower`(name) FROM orders
