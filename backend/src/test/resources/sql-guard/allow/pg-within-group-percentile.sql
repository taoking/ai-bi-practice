# dialect: POSTGRESQL
# expect: ALLOW
---
SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY amount), percentile_disc(0.5) WITHIN GROUP (ORDER BY amount) FROM public.orders
