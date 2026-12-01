#!/usr/bin/env bash
# Creates the two non-superuser accounts of the sample PG (PRD US-18).
# Runs from /docker-entrypoint-initdb.d after 10-schema-and-data.sql.
# The superuser is $POSTGRES_USER (compose: postgres) with $POSTGRES_PASSWORD.
#
# Required environment:
#   SAMPLE_PG_READER_PASSWORD  password of bi_reader (SELECT only)
#   SAMPLE_PG_WRITER_PASSWORD  password of bi_writer (SELECT + INSERT on sample.feedback)
#
# The entrypoint may source this file, so it does not change shell options
# and only exits on error.

if [ -z "${SAMPLE_PG_READER_PASSWORD:-}" ] || [ -z "${SAMPLE_PG_WRITER_PASSWORD:-}" ]; then
  echo "sample-data: SAMPLE_PG_READER_PASSWORD and SAMPLE_PG_WRITER_PASSWORD must be set" >&2
  exit 1
fi

# psql reads the passwords from its own environment with \getenv (psql 15+),
# so they never appear in a command line (ps, /proc/<pid>/cmdline). psql
# variables (:'name') quote them safely; the heredoc is not expanded by the
# shell.
psql -v ON_ERROR_STOP=1 --no-psqlrc \
  --username "${POSTGRES_USER:-postgres}" --dbname "${POSTGRES_DB:-${POSTGRES_USER:-postgres}}" <<'SQL' || exit 1
\getenv reader_pw SAMPLE_PG_READER_PASSWORD
\getenv writer_pw SAMPLE_PG_WRITER_PASSWORD
CREATE ROLE bi_reader LOGIN PASSWORD :'reader_pw';
CREATE ROLE bi_writer LOGIN PASSWORD :'writer_pw';

-- reader: SELECT only (ADR-006 section 1 must classify it as READ_ONLY)
GRANT USAGE ON SCHEMA sample TO bi_reader;
GRANT SELECT ON ALL TABLES IN SCHEMA sample TO bi_reader;

-- writer: the same, plus INSERT on exactly one table (ADR-006 -> WRITABLE)
GRANT USAGE ON SCHEMA sample TO bi_writer;
GRANT SELECT ON ALL TABLES IN SCHEMA sample TO bi_writer;
GRANT INSERT ON sample.feedback TO bi_writer;
SQL

echo "sample-data: created bi_reader and bi_writer"
