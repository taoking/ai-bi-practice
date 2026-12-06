# dialect: POSTGRESQL
# expect: ALLOW
---
  SELECT id, region, amount FROM public.orders WHERE amount > 0 ORDER BY id DESC LIMIT 10;  
