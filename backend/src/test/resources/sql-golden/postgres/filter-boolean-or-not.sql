SELECT COUNT("order_id") FROM "sample"."sales_orders" WHERE ("is_paid" = ? AND (NOT ("region" = ?) OR ("quantity" > ? AND "quantity" < ?)) AND (TRUE OR "region" IS NULL)) LIMIT 2
