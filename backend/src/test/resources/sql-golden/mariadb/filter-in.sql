SELECT `region`, SUM(`amount`) FROM `sample`.`sales_orders` WHERE (`region` IN (?, ?) AND `category` NOT IN (?, ?)) GROUP BY `region` ORDER BY `region` IS NULL, `region` ASC LIMIT 1001
