# dialect: POSTGRESQL
# expect: ALLOW
---
SELECT o.id, c.name FROM (public.orders o INNER JOIN public.customers c ON o.customer_id = c.id) LEFT JOIN public.regions r USING (region_id) WHERE o.status <> 'cancelled' AND o.amount != 0
