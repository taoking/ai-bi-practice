# dialect: MYSQL
# expect: ALLOW
---
SELECT id, region, amount FROM orders WHERE amount > 0 ORDER BY id DESC LIMIT 10;
