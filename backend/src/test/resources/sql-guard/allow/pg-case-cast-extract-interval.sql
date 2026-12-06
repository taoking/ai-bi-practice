# dialect: POSTGRESQL
# expect: ALLOW
---
SELECT CASE WHEN amount > 100 THEN 'high' ELSE 'low' END, CAST(amount AS DECIMAL(10, 2)), amount::numeric, created_at::date, EXTRACT(YEAR FROM created_at), created_at + INTERVAL '7 days', CURRENT_DATE, CURRENT_TIMESTAMP FROM public.orders WHERE amount BETWEEN 1 AND 1000 AND name LIKE '%ab%' AND name ILIKE '%cd%' AND note IS NOT NULL AND deleted_at IS NULL
