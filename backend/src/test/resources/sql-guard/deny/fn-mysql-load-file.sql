# dialect: MYSQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FUNCTION_NOT_ALLOWED
# function: load_file
---
SELECT load_file('/etc/passwd')
