# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FORBIDDEN_NODE
---
SELECT * FROM public.orders, LATERAL concat(VARIADIC pg_sleep(5))
