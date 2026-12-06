# dialect: MYSQL
# expect: ALLOW
---
SELECT group_concat(DISTINCT name ORDER BY id DESC SEPARATOR ','), if(amount > 0, 1, 0), ifnull(amount, 0), trim(BOTH ' ' FROM name), position('a' IN name), substring(name FROM 1 FOR 3) FROM orders
