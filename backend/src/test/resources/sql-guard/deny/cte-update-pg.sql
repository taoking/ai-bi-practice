# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: NOT_SELECT
---
WITH x AS (UPDATE public.orders SET amount = 0 RETURNING *) SELECT * FROM x
