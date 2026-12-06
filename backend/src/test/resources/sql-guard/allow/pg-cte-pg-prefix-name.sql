# dialect: POSTGRESQL
# expect: ALLOW
---
WITH pg_x AS (SELECT 1 AS a) SELECT a FROM pg_x
