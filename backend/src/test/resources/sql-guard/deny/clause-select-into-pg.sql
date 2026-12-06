# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FORBIDDEN_CLAUSE
---
SELECT * INTO public.t2 FROM public.orders
