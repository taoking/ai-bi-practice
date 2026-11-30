#!/usr/bin/env bash
# Makes sure the MySQL time zone tables are loaded (架构 §1.2, §2.8.3):
# the backend runs `SET time_zone = 'Asia/Shanghai'` etc., which needs them.
# Asserts mysql.time_zone_name is not empty; loads the tables with
# mysql_tzinfo_to_sql when it is (e.g. MYSQL_INITDB_SKIP_TZINFO was set).
#
# Runs from /docker-entrypoint-initdb.d (temporary server, socket only).
# The entrypoint may source this file, so it does not change shell options
# and only exits on error.

if [ -z "${MYSQL_ROOT_PASSWORD:-}" ]; then
  echo "sample-data: MYSQL_ROOT_PASSWORD must be set" >&2
  exit 1
fi

sample_mysql() {
  MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket \
    --socket="${SOCKET:-/var/run/mysqld/mysqld.sock}" -uroot -N -B "$@"
}

tz_count=$(sample_mysql -e "SELECT COUNT(*) FROM mysql.time_zone_name") || exit 1
if [ "$tz_count" -gt 0 ]; then
  echo "sample-data: time zone tables already loaded ($tz_count names)"
else
  echo "sample-data: time zone tables empty, loading with mysql_tzinfo_to_sql"
  mysql_tzinfo_to_sql /usr/share/zoneinfo | sample_mysql mysql || exit 1
  tz_count=$(sample_mysql -e "SELECT COUNT(*) FROM mysql.time_zone_name") || exit 1
fi

shanghai=$(sample_mysql -e "SELECT CONVERT_TZ('2026-01-01 00:00:00', '+00:00', 'Asia/Shanghai')") || exit 1
if [ "$tz_count" -le 0 ] || [ "$shanghai" != "2026-01-01 08:00:00" ]; then
  echo "sample-data: time zone tables unusable (names=$tz_count, CONVERT_TZ=$shanghai)" >&2
  exit 1
fi
echo "sample-data: time zone check passed (UTC 2026-01-01 00:00:00 -> Asia/Shanghai $shanghai)"
