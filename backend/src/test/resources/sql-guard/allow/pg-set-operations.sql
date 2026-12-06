# dialect: POSTGRESQL
# expect: ALLOW
---
(SELECT id FROM public.orders) UNION ALL (SELECT id FROM public.refunds) INTERSECT SELECT id FROM public.active_orders EXCEPT SELECT id FROM public.cancelled_orders
