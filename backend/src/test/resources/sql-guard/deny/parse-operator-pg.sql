# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_PARSE_ERROR
---
SELECT 1 OPERATOR(public.+) 2
