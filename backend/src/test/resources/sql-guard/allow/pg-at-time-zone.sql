# dialect: POSTGRESQL
# expect: ALLOW
---
SELECT ts AT TIME ZONE 'Asia/Shanghai' FROM public.orders
