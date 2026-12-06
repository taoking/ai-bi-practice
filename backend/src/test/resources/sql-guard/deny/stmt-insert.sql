# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: NOT_SELECT
---
INSERT INTO public.orders (id) VALUES (1)
