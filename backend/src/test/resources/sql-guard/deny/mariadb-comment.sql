# dialect: MARIADB
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: UNSUPPORTED_SYNTAX
---
SELECT 1 /*M! + 2 */
