# dialect: MYSQL
# expect: ALLOW
---
SELECT 'it''s' AS a, 'Route E' AS b, '#FF0000' AS c, 'a--b' AS d, '/* x */' AS e, '$100' AS f, '中文
多行' AS g FROM orders
