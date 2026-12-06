# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: SYSTEM_SCHEMA_FORBIDDEN
---
SELECT * FROM public.orders o JOIN pg_catalog.pg_class c ON o.id = c.oid
