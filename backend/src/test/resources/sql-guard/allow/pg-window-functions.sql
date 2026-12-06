# dialect: POSTGRESQL
# expect: ALLOW
---
SELECT id, row_number() OVER (PARTITION BY region ORDER BY amount DESC), rank() OVER w, dense_rank() OVER w, percent_rank() OVER w, cume_dist() OVER w, ntile(4) OVER w, lag(amount, 1, 0) OVER w, lead(amount, 1, 0) OVER w, first_value(amount) OVER w, last_value(amount) OVER w, nth_value(amount, 2) OVER w, sum(amount) OVER (PARTITION BY region ORDER BY created_at ROWS BETWEEN 1 PRECEDING AND CURRENT ROW), count(*) FILTER (WHERE amount > 0) FROM public.orders WINDOW w AS (PARTITION BY region ORDER BY amount DESC)
