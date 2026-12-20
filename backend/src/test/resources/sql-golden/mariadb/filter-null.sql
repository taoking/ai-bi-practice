SELECT COUNT(`order_id`) FROM `sample`.`sales_orders` WHERE (`channel` IS NULL AND `paid_at` IS NOT NULL) LIMIT 2
