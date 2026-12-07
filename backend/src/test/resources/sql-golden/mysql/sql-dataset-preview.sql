SELECT `region`, `amount` FROM (SELECT region, amount FROM `sample`.`sales_orders`) AS `t` LIMIT 101
