# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FUNCTION_NOT_ALLOWED
# function: pg_logical_emit_message
---
SELECT pg_logical_emit_message(true, 'tag', 'msg')
