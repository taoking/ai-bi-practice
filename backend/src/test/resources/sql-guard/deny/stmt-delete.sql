# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: NOT_SELECT
---
DELETE FROM public.orders
