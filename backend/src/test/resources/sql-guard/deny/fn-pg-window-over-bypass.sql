# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FUNCTION_NOT_ALLOWED
# function: pg_sleep
---
SELECT "pg_sleep"(1) OVER () FROM public.orders
