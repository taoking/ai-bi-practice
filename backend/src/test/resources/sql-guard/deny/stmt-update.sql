# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: NOT_SELECT
---
UPDATE public.orders SET amount = 0
