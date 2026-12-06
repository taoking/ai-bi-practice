# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FUNCTION_NOT_ALLOWED
# function: pg_sleep
---
SELECT string_agg(name, ',' ORDER BY pg_sleep(1)) FROM public.orders
