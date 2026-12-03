SELECT "channel" FROM "sample"."sales_orders" WHERE "channel" IS NOT NULL GROUP BY "channel" ORDER BY "channel" ASC NULLS LAST LIMIT 1001
