# dialect: MARIADB
# expect: DENY
# errorCode: SQL_NOT_ALLOWED
# reason: SYSTEM_SCHEMA_FORBIDDEN
---
SELECT * FROM `MySQL`.`user`
