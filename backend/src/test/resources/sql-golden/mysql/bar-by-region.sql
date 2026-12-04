SELECT `region`, SUM(`amount`), AVG(`quantity`) FROM `sample`.`sales_orders` GROUP BY `region` ORDER BY SUM(`amount`) IS NULL, SUM(`amount`) DESC LIMIT 1001
