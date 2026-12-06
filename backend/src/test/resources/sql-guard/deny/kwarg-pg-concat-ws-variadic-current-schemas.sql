# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FORBIDDEN_NODE
---
SELECT concat_ws(',', VARIADIC current_schemas(true)) FROM public.orders
