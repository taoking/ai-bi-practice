SELECT "region", SUM("amount"), AVG("quantity") FROM "sample"."sales_orders" GROUP BY "region" ORDER BY SUM("amount") DESC NULLS LAST LIMIT 1001
