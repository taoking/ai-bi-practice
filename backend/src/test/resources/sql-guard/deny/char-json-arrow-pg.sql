# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: UNSUPPORTED_SYNTAX
---
SELECT data->>'a' FROM public.orders
