# dialect: POSTGRESQL
# expect: ALLOW
---
SELECT trim(BOTH ' ' FROM name), trim(name), position('a' IN name), substring(name FROM 1 FOR 3), string_agg(name, ',' ORDER BY id DESC), coalesce(a, b), nullif(a, 0), greatest(a, b), least(a, b) FROM public.orders
