# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FORBIDDEN_NODE
---
SELECT CURRENT_TIME FROM public.orders
