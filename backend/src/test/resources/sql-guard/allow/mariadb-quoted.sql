# dialect: MARIADB
# expect: ALLOW
---
SELECT GROUP_CONCAT(`name` SEPARATOR ',') FROM `sample`.`orders`
