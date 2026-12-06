# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FUNCTION_NOT_ALLOWED
# function: current_schema
---
SELECT CURRENT_SCHEMA FROM public.orders
