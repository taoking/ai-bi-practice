# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: UNSUPPORTED_SYNTAX
---
SELECT $a1$||'$a1$ AS a, query_to_xml('SELECT 1', true, false, '') AS b, $a1$'||$a1$ AS c
