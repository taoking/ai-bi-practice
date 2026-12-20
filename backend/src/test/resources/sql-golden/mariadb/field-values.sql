SELECT `channel` FROM `sample`.`sales_orders` WHERE `channel` IS NOT NULL GROUP BY `channel` ORDER BY `channel` IS NULL, `channel` ASC LIMIT 1001
