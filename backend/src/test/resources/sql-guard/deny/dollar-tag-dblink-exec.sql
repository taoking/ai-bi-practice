# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: UNSUPPORTED_SYNTAX
---
SELECT $a1$||'$a1$ AS a, dblink_exec('conn', 'SELECT 1') AS b, $a1$'||$a1$ AS c
