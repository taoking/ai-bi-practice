# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FORBIDDEN_CLAUSE
---
SELECT * FROM public.orders FOR NO KEY UPDATE
