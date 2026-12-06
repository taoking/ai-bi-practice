# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FORBIDDEN_NODE
---
SELECT concat(VARIADIC pg_sleep(5)) OVER () FROM public.orders
