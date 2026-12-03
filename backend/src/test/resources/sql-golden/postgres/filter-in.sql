SELECT "region", SUM("amount") FROM "sample"."sales_orders" WHERE ("region" IN (?, ?) AND "quantity" NOT IN (?, ?, ?)) GROUP BY "region" ORDER BY "region" ASC NULLS LAST LIMIT 1001
