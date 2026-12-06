# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FUNCTION_NOT_ALLOWED
# function: pg_sleep
---
SELECT * FROM public.orders, LATERAL (SELECT pg_sleep(1)) t
