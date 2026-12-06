# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: FORBIDDEN_NODE
---
SELECT XMLSERIALIZE(CONTENT x AS text) FROM public.orders
