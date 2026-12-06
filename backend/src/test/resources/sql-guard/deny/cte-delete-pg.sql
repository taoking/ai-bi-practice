# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: NOT_SELECT
---
WITH x AS (DELETE FROM public.orders RETURNING *) SELECT * FROM x
