SELECT SUM(`amount`), AVG(`amount`), COUNT(DISTINCT `customer_name`) FROM `sample`.`sales_orders` WHERE `is_paid` = ? LIMIT 101
