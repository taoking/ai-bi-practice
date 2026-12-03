SELECT SUM("amount") FROM "sample"."sales_orders" WHERE ("order_date" BETWEEN ? AND ? AND "order_time" >= ? AND "order_time" < ?) LIMIT 2
