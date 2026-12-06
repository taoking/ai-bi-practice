# dialect: MYSQL
# expect: ALLOW
---
SELECT convert_tz(ts, '+00:00', '+08:00'), from_unixtime(n), unix_timestamp(ts), yearweek(ts), DATE_ADD(ts, INTERVAL 7 DAY), TIMESTAMPDIFF(DAY, a, b) FROM orders
