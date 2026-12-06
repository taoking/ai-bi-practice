# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: NOT_SELECT
---
WITH x AS (INSERT INTO public.orders (id) VALUES (1) RETURNING *) SELECT * FROM x
