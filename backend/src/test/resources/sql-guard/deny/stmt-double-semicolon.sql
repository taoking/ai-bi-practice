# dialect: POSTGRESQL
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: MULTIPLE_STATEMENTS
---
SELECT 1;;
