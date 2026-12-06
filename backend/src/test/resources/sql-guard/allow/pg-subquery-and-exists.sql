# dialect: POSTGRESQL
# expect: ALLOW
---
SELECT o.id, (SELECT max(amount) FROM public.orders) AS max_amt FROM (SELECT id, customer_id FROM public.orders) o WHERE o.customer_id IN (SELECT id FROM public.customers) AND EXISTS (SELECT 1 FROM public.payments p WHERE p.order_id = o.id)
