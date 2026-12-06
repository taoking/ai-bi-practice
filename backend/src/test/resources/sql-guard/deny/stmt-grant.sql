# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: NOT_SELECT
---
GRANT SELECT ON public.orders TO public
