#!/usr/bin/env bash
# Makes sure the MariaDB time zone tables are loaded (架构 §1.2, §2.8.3):
# the backend runs `SET time_zone = 'Asia/Shanghai'` etc., which needs them.
# Asserts mysql.time_zone_name is not empty; loads the tables with
# mariadb-tzinfo-to-sql when it is (e.g. MARIADB_INITDB_SKIP_TZINFO was set).
#
# Runs from /docker-entrypoint-initdb.d (temporary server, socket only).
# The entrypoint may source this file, so it does not change shell options
# and only exits on error.

if [ -z "${MARIADB_ROOT_PASSWORD:-}" ]; then
  echo "sample-data: MARIADB_ROOT_PASSWORD must be set" >&2
  exit 1
fi

sample_mariadb() {
  MYSQL_PWD="$MARIADB_ROOT_PASSWORD" mariadb --protocol=socket \
    --socket="${SOCKET:-/var/run/mysqld/mysqld.sock}" -uroot -N -B "$@"
}

tz_count=$(sample_mariadb -e "SELECT COUNT(*) FROM mysql.time_zone_name") || exit 1
if [ "$tz_count" -gt 0 ]; then
  echo "sample-data: time zone tables already loaded ($tz_count names)"
else
  echo "sample-data: time zone tables empty, loading with mariadb-tzinfo-to-sql"
  mariadb-tzinfo-to-sql /usr/share/zoneinfo | sample_mariadb mysql || exit 1
  tz_count=$(sample_mariadb -e "SELECT COUNT(*) FROM mysql.time_zone_name") || exit 1
fi

shanghai=$(sample_mariadb -e "SELECT CONVERT_TZ('2026-01-01 00:00:00', '+00:00', 'Asia/Shanghai')") || exit 1
if [ "$tz_count" -le 0 ] || [ "$shanghai" != "2026-01-01 08:00:00" ]; then
  echo "sample-data: time zone tables unusable (names=$tz_count, CONVERT_TZ=$shanghai)" >&2
  exit 1
fi
echo "sample-data: time zone check passed (UTC 2026-01-01 00:00:00 -> Asia/Shanghai $shanghai)"
