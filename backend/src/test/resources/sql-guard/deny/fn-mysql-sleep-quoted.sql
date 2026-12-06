# dialect: MYSQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FUNCTION_NOT_ALLOWED
# function: sleep
---
SELECT `sleep`(1)
