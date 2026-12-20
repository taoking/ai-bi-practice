#!/usr/bin/env bash
# Creates the two non-root accounts of the sample MariaDB (PRD US-18).
# Runs from /docker-entrypoint-initdb.d after 10-schema-and-data.sql.
# The superuser is root with $MARIADB_ROOT_PASSWORD.
#
# Required environment:
#   MARIADB_ROOT_PASSWORD           (compose: from SAMPLE_MARIADB_ROOT_PASSWORD)
#   SAMPLE_MARIADB_READER_PASSWORD  password of bi_reader (SELECT only)
#   SAMPLE_MARIADB_WRITER_PASSWORD  password of bi_writer (SELECT + INSERT on sample.feedback)
#
# The entrypoint may source this file, so it does not change shell options
# and only exits on error.

if [ -z "${MARIADB_ROOT_PASSWORD:-}" ] || [ -z "${SAMPLE_MARIADB_READER_PASSWORD:-}" ] \
  || [ -z "${SAMPLE_MARIADB_WRITER_PASSWORD:-}" ]; then
  echo "sample-data: MARIADB_ROOT_PASSWORD, SAMPLE_MARIADB_READER_PASSWORD and SAMPLE_MARIADB_WRITER_PASSWORD must be set" >&2
  exit 1
fi

# The mariadb client has no bind variables, so write the password as a string
# literal: double backslashes (sql_mode has no NO_BACKSLASH_ESCAPES) and
# single quotes.
sample_sql_string() {
  printf "'%s'" "$(printf '%s' "$1" | sed -e 's/\\/\\\\/g' -e "s/'/''/g")"
}

sample_reader_pw=$(sample_sql_string "$SAMPLE_MARIADB_READER_PASSWORD")
sample_writer_pw=$(sample_sql_string "$SAMPLE_MARIADB_WRITER_PASSWORD")

MYSQL_PWD="$MARIADB_ROOT_PASSWORD" mariadb --protocol=socket \
  --socket="${SOCKET:-/var/run/mysqld/mysqld.sock}" -uroot <<SQL || exit 1
CREATE USER 'bi_reader'@'%' IDENTIFIED BY ${sample_reader_pw};
CREATE USER 'bi_writer'@'%' IDENTIFIED BY ${sample_writer_pw};

-- reader: SELECT only (ADR-006 section 1 must classify it as READ_ONLY)
GRANT SELECT ON \`sample\`.* TO 'bi_reader'@'%';

-- writer: the same, plus INSERT on exactly one table (ADR-006 -> WRITABLE)
GRANT SELECT ON \`sample\`.* TO 'bi_writer'@'%';
GRANT INSERT ON \`sample\`.\`feedback\` TO 'bi_writer'@'%';
SQL

unset sample_reader_pw sample_writer_pw
echo "sample-data: created bi_reader and bi_writer"
