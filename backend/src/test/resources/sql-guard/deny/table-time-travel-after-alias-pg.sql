# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FORBIDDEN_NODE
---
SELECT * FROM public.orders AS x FOR SYSTEM_TIME AS OF '2020-01-01'
