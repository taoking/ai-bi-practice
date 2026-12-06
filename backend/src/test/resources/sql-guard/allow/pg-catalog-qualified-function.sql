# dialect: POSTGRESQL
# expect: ALLOW
---
SELECT pg_catalog.lower(name), "pg_catalog".upper(name), PG_CATALOG.trim(name) FROM public.orders
