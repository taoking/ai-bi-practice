# dialect: POSTGRESQL
# expect: ALLOW
---
WITH RECURSIVE nums(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM nums WHERE n < 5),
recent AS (SELECT id, amount FROM public.orders WHERE amount >= 10)
SELECT r.id, n.n FROM recent r JOIN nums n ON r.id = n.n
