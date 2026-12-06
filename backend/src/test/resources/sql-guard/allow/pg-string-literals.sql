# dialect: POSTGRESQL
# expect: ALLOW
---
SELECT 'it''s' AS a, 'Route E' AS b, '#FF0000' AS c, 'a--b' AS d, '/* x */' AS e, '中文内容
第二行' AS f FROM public.orders
