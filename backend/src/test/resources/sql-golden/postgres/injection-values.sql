SELECT COUNT("order_id") FROM "sample"."sales_orders" WHERE ("region" = ? OR LOWER("product_name") LIKE LOWER(?) ESCAPE '!' OR "region" IN (?, ?, ?)) LIMIT 2
