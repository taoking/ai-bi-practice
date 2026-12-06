# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FORBIDDEN_NODE
---
SELECT CAST(1 AS VARCHAR(pg_sleep(1))) FROM public.orders
