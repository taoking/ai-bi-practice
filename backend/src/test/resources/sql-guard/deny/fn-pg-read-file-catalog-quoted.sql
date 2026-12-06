# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FUNCTION_NOT_ALLOWED
# function: pg_read_file
---
SELECT pg_catalog."pg_read_file"('x')
