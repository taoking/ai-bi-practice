#!/usr/bin/env python3
"""Start the sample PG, MySQL and MariaDB with `docker run` and verify them.

Checks (issue #25 / PRD US-18):
  - the init scripts run on postgres:18.7, mysql:8.4.13 and mariadb:11.4.14;
  - superuser, bi_reader and bi_writer can log in over the network with the
    configured passwords (wrong password is rejected);
  - bi_reader only has SELECT, bi_writer additionally has INSERT on exactly
    sample.feedback (checked the way ADR-006 section 1 does, plus real writes);
  - MySQL and MariaDB time zone tables are loaded;
  - table/column lists and system types match expected/expected.json;
  - the same queries give the same results on all three databases, and those
    results equal expected/expected.json;
  - the slow view takes about 5 seconds.

Needs only Python 3.10+ and Docker. Three database containers, a client
container per database and a network are created and removed (keep them with
--keep). Their names carry a random run ID (bi-sample-verify-<run>-*) and a
label bi-sample-verify=<run>, so concurrent runs and leftovers of an
interrupted run do not collide.

Usage:
  python3 sample-data/verify.py [--keep] [--pg-image IMG] [--mysql-image IMG] [--mariadb-image IMG]
"""
from __future__ import annotations

import argparse
import datetime as dt
import json
import secrets
import subprocess
import sys
import time
from decimal import Decimal, InvalidOperation, localcontext
from itertools import combinations
from pathlib import Path

import generate as gen

IMAGES = {"pg": "postgres:18.7", "mysql": "mysql:8.4.13", "mariadb": "mariadb:11.4.14"}  # ADR-001
# Unique per run: concurrent runs and leftovers of an interrupted run never
# share a name. The label lets leftovers be found and removed by hand (README).
RUN_ID = secrets.token_hex(4)
LABEL = f"bi-sample-verify={RUN_ID}"
NET = f"bi-sample-verify-{RUN_ID}"
PG = f"{NET}-pg"
MY_SERVERS = {db: f"{NET}-{db}" for db in ("mysql", "mariadb")}
PG_CLI = f"{NET}-pg-client"
MY_CLIENTS = {db: f"{server}-client" for db, server in MY_SERVERS.items()}

# Throwaway passwords with characters that need quoting, to test the scripts.
PW = {
    "pg_super": "verify-super-pw",
    "pg_reader": "rd pw 'q\" $x \\ end",
    "pg_writer": "wr'it\"er\\pw$1",
    "my_root": "verify-root-pw",
    "my_reader": "rd pw 'q\" $x \\ end",
    "my_writer": "wr'it\"er\\pw$1",
}

ROOT = Path(__file__).resolve().parent
EXPECTED = json.loads((ROOT / "expected" / "expected.json").read_text(encoding="utf-8"))
RESULTS: list[tuple[str, bool, str]] = []


def sh(args: list[str], stdin: str | None = None, check: bool = False) -> subprocess.CompletedProcess:
    p = subprocess.run(args, input=stdin, capture_output=True, text=True, encoding="utf-8")
    if check and p.returncode != 0:
        raise RuntimeError(f"{' '.join(args[:4])}... failed: {p.stderr.strip()}")
    return p


def record(name: str, ok: bool, detail: str = "") -> None:
    RESULTS.append((name, ok, detail))
    print(f"[{'PASS' if ok else 'FAIL'}] {name}" + (f" -- {detail}" if detail and not ok else ""))


# ---------------------------------------------------------------------------
# containers
# ---------------------------------------------------------------------------

def cleanup() -> None:
    for c in (PG, PG_CLI, *MY_SERVERS.values(), *MY_CLIENTS.values()):
        sh(["docker", "rm", "-f", "-v", c])
    sh(["docker", "network", "rm", NET])


def start() -> None:
    sh(["docker", "network", "create", "--label", LABEL, NET], check=True)
    sh(["docker", "run", "-d", "--name", PG, "--label", LABEL, "--network", NET,
        "-e", "POSTGRES_USER=postgres", "-e", f"POSTGRES_PASSWORD={PW['pg_super']}", "-e", "POSTGRES_DB=sample",
        "-e", f"SAMPLE_PG_READER_PASSWORD={PW['pg_reader']}",
        "-e", f"SAMPLE_PG_WRITER_PASSWORD={PW['pg_writer']}",
        "-v", f"{ROOT / 'pg'}:/docker-entrypoint-initdb.d:ro", IMAGES["pg"]], check=True)
    for db, server in MY_SERVERS.items():
        prefix = db.upper()
        sh(["docker", "run", "-d", "--name", server, "--label", LABEL, "--network", NET,
            "-e", f"{prefix}_ROOT_PASSWORD={PW['my_root']}",
            "-e", f"SAMPLE_{prefix}_READER_PASSWORD={PW['my_reader']}",
            "-e", f"SAMPLE_{prefix}_WRITER_PASSWORD={PW['my_writer']}",
            "-v", f"{ROOT / db}:/docker-entrypoint-initdb.d:ro", IMAGES[db]], check=True)
    for db, name in {"pg": PG_CLI, **MY_CLIENTS}.items():
        sh(["docker", "run", "-d", "--name", name, "--label", LABEL, "--network", NET,
            "--entrypoint", "sleep", IMAGES[db], "infinity"], check=True)


def running(name: str) -> bool:
    return sh(["docker", "inspect", "-f", "{{.State.Running}}", name]).stdout.strip() == "true"


def wait_ready(timeout: int = 240) -> None:
    deadline = time.time() + timeout
    ready = dict.fromkeys([PG, *MY_SERVERS.values()], False)
    while time.time() < deadline and not all(ready.values()):
        for c in ready:
            if not running(c):
                logs = sh(["docker", "logs", "--tail", "40", c])
                raise RuntimeError(f"{c} exited during init:\n{logs.stdout}{logs.stderr}")
        if not ready[PG]:
            ready[PG] = sh(["docker", "exec", PG_CLI, "pg_isready", "-q", "-h", PG]).returncode == 0
        for db, server in MY_SERVERS.items():
            if not ready[server]:
                # The init server listens on the socket only.
                ready[server] = my_run(db, "root", PW["my_root"], "SELECT 1;").returncode == 0
        time.sleep(1)
    if not all(ready.values()):
        raise RuntimeError(f"not ready after {timeout}s: {ready}")


# ---------------------------------------------------------------------------
# clients (always over TCP from another container, like the backend)
# ---------------------------------------------------------------------------

def pg_run(user: str, pw: str, sql: str) -> subprocess.CompletedProcess:
    return sh(["docker", "exec", "-i", "-e", f"PGPASSWORD={pw}", PG_CLI,
               "psql", f"host={PG} dbname=sample user={user}", "-X", "-q", "-A", "-t",
               "-F", "\t", "-P", "null=\\N", "-v", "ON_ERROR_STOP=1", "-f", "-"], stdin=sql)


def my_run(db: str, user: str, pw: str, sql: str) -> subprocess.CompletedProcess:
    return sh(["docker", "exec", "-i", "-e", f"MYSQL_PWD={pw}", MY_CLIENTS[db], db,
               "-h", MY_SERVERS[db], "-u", user,
               "--default-character-set=utf8mb4", "-N", "-B", "-r", "sample"], stdin=sql)


def rows(p: subprocess.CompletedProcess, null: str) -> list[tuple]:
    if p.returncode != 0:
        raise RuntimeError(p.stderr.strip())
    out = []
    for line in p.stdout.splitlines():
        if line == "":
            continue
        out.append(tuple(None if c == null else c for c in line.split("\t")))
    return out


def pg_rows(sql: str, user: str = "bi_reader", pw: str | None = None) -> list[tuple]:
    return rows(pg_run(user, pw or PW["pg_reader"], sql), "\\N")


def my_rows(db: str, sql: str, user: str = "bi_reader", pw: str | None = None) -> list[tuple]:
    return rows(my_run(db, user, pw or PW["my_reader"], sql), "NULL")


def norm_cell(c):
    if c is None:
        return None
    if c in ("t", "true", "TRUE"):
        return True
    if c in ("f", "false", "FALSE"):
        return False
    try:
        return Decimal(c)
    except InvalidOperation:
        return c


def norm(rs) -> list[tuple]:
    return sorted((tuple(norm_cell(c) for c in r) for r in rs), key=lambda r: tuple((x is None, str(x)) for x in r))


def compare(name: str, pg_sql: str, my_sql: str, expected: list[tuple]) -> None:
    try:
        a = norm(pg_rows(pg_sql))
        for db in MY_SERVERS:
            b = norm(my_rows(db, my_sql))
            if a != b:
                record(name, False, f"PG != {db}: first diff {first_diff(a, b)}")
                return
    except RuntimeError as e:
        record(name, False, str(e))
        return
    e = norm([tuple(None if v is None else str(v) for v in r) for r in expected])
    if a != e:
        record(name, False, f"DB != expected: first diff {first_diff(a, e)}")
    else:
        record(name, True)


def first_diff(a, b):
    for x, y in zip(a, b):
        if x != y:
            return f"{x} vs {y}"
    return f"row count {len(a)} vs {len(b)}"


# ---------------------------------------------------------------------------
# checks
# ---------------------------------------------------------------------------

PG_PRIV_SQL = """
SELECT r.rolsuper, r.rolcreatedb, r.rolcreaterole, r.rolreplication, r.rolbypassrls,
       has_database_privilege(current_database(), 'CREATE'),
       (SELECT coalesce(bool_or(has_schema_privilege(n.oid, 'CREATE')), false) FROM pg_namespace n
         WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
           AND n.nspname NOT LIKE 'pg_toast%' AND n.nspname NOT LIKE 'pg_temp_%'),
       (SELECT coalesce(string_agg(n.nspname || '.' || c.relname, ',' ORDER BY c.relname), '') FROM pg_class c
          JOIN pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname NOT IN ('pg_catalog', 'information_schema') AND n.nspname NOT LIKE 'pg_%'
           AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
           AND (has_table_privilege(c.oid, 'INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER, MAINTAIN')
                OR has_any_column_privilege(c.oid, 'INSERT, UPDATE, REFERENCES'))),
       (SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname = 'sample' AND c.relkind IN ('r', 'v') AND has_table_privilege(c.oid, 'SELECT')),
       (SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
         WHERE c.relkind = 'S' AND n.nspname NOT LIKE 'pg_%'
           AND CASE WHEN c.relkind = 'S' THEN has_sequence_privilege(c.oid, 'UPDATE') ELSE false END)
  FROM pg_roles r WHERE r.rolname = current_user;
"""


def check_accounts_pg() -> None:
    sup = pg_run("postgres", PW["pg_super"], "SELECT rolsuper FROM pg_roles WHERE rolname = current_user;")
    record("pg: superuser postgres logs in and is superuser", sup.returncode == 0 and sup.stdout.strip() == "t",
           sup.stderr.strip())
    bad = pg_run("bi_reader", "wrong-password", "SELECT 1;")
    record("pg: wrong password is rejected", bad.returncode != 0 and "password authentication failed" in bad.stderr,
           bad.stderr.strip())
    n_tables = len(gen.COLUMNS) + 1  # + slow_view
    for user, pw, writable in (("bi_reader", PW["pg_reader"], ""), ("bi_writer", PW["pg_writer"], "sample.feedback")):
        p = pg_run(user, pw, PG_PRIV_SQL)
        if p.returncode != 0:
            record(f"pg: {user} logs in", False, p.stderr.strip())
            continue
        record(f"pg: {user} logs in", True)
        got = p.stdout.strip().split("\t")
        want = ["f", "f", "f", "f", "f", "f", "f", writable, str(n_tables), "0"]
        record(f"pg: {user} privileges (ADR-006 checks: role attrs, db/schema CREATE, non-SELECT table privs, "
               f"sequences)", got == want, f"got {got}, want {want}")
    # real writes
    r = pg_run("bi_reader", PW["pg_reader"], "INSERT INTO sample.feedback VALUES (99, '2026-01-01', 'x');")
    record("pg: bi_reader cannot INSERT", r.returncode != 0 and "permission denied" in r.stderr, r.stderr.strip())
    r = pg_run("bi_reader", PW["pg_reader"], "CREATE TABLE public.x (id int);")
    record("pg: bi_reader cannot CREATE TABLE in public", r.returncode != 0 and "permission denied" in r.stderr,
           r.stderr.strip())
    r = pg_run("bi_writer", PW["pg_writer"],
               "BEGIN; INSERT INTO sample.feedback VALUES (99, '2026-01-01', 'x'); ROLLBACK;")
    record("pg: bi_writer can INSERT into sample.feedback", r.returncode == 0, r.stderr.strip())
    r = pg_run("bi_writer", PW["pg_writer"], "UPDATE sample.feedback SET content = 'y';")
    record("pg: bi_writer cannot UPDATE sample.feedback", r.returncode != 0 and "permission denied" in r.stderr,
           r.stderr.strip())
    r = pg_run("bi_writer", PW["pg_writer"], "INSERT INTO sample.regions VALUES ('X', 'X', NULL, '2026-01-01');")
    record("pg: bi_writer cannot INSERT into other tables", r.returncode != 0 and "permission denied" in r.stderr,
           r.stderr.strip())


def check_accounts_mysql(db: str) -> None:
    r = my_run(db, "root", PW["my_root"], "SHOW GRANTS;")
    # MySQL 8 lists the static privileges one by one instead of ALL PRIVILEGES
    root_ok = any(ln.startswith("GRANT ") and " SUPER," in ln and ln.endswith(" ON *.* TO `root`@`%` WITH GRANT OPTION")
                  for ln in r.stdout.splitlines())
    if db == "mariadb":
        root_ok = any(ln.startswith("GRANT ALL PRIVILEGES ON *.* TO `root`@`%` ")
                      and ln.endswith(" WITH GRANT OPTION") for ln in r.stdout.splitlines())
    record(f"{db}: root logs in with SUPER ... ON *.* WITH GRANT OPTION", r.returncode == 0 and root_ok,
           r.stderr.strip())
    bad = my_run(db, "bi_reader", "wrong-password", "SELECT 1;")
    record(f"{db}: wrong password is rejected", bad.returncode != 0 and "1045" in bad.stderr, bad.stderr.strip())
    want = {
        "bi_reader": ["GRANT USAGE ON *.* TO `bi_reader`@`%`",
                      "GRANT SELECT ON `sample`.* TO `bi_reader`@`%`"],
        "bi_writer": ["GRANT USAGE ON *.* TO `bi_writer`@`%`",
                      "GRANT SELECT ON `sample`.* TO `bi_writer`@`%`",
                      "GRANT INSERT ON `sample`.`feedback` TO `bi_writer`@`%`"],
    }
    for user, pw in (("bi_reader", PW["my_reader"]), ("bi_writer", PW["my_writer"])):
        r = my_run(db, user, pw, "SHOW GRANTS;")
        record(f"{db}: {user} logs in", r.returncode == 0, r.stderr.strip())
        # MariaDB includes the password hash in its USAGE grant.
        got = sorted(ln.partition(" IDENTIFIED BY PASSWORD ")[0] if db == "mariadb" else ln
                     for ln in r.stdout.strip().splitlines())
        record(f"{db}: {user} SHOW GRANTS", got == sorted(want[user]), f"got {got}")
    r = my_run(db, "bi_reader", PW["my_reader"], "INSERT INTO feedback VALUES (99, '2026-01-01', 'x');")
    record(f"{db}: bi_reader cannot INSERT", r.returncode != 0 and "1142" in r.stderr, r.stderr.strip())
    r = my_run(db, "bi_writer", PW["my_writer"],
               "START TRANSACTION; INSERT INTO feedback VALUES (99, '2026-01-01', 'x'); ROLLBACK;")
    record(f"{db}: bi_writer can INSERT into sample.feedback", r.returncode == 0, r.stderr.strip())
    r = my_run(db, "bi_writer", PW["my_writer"], "UPDATE feedback SET content = 'y';")
    record(f"{db}: bi_writer cannot UPDATE sample.feedback", r.returncode != 0 and "1142" in r.stderr,
           r.stderr.strip())
    r = my_run(db, "bi_writer", PW["my_writer"], "INSERT INTO regions VALUES ('X', 'X', NULL, '2026-01-01');")
    record(f"{db}: bi_writer cannot INSERT into other tables", r.returncode != 0 and "1142" in r.stderr,
           r.stderr.strip())


def check_timezone_mysql(db: str) -> None:
    r = my_run(db, "root", PW["my_root"], "SELECT COUNT(*) FROM mysql.time_zone_name;")
    count = int(r.stdout.strip() or 0) if r.returncode == 0 else 0
    record(f"{db}: time zone tables loaded", count > 0, f"count={count} {r.stderr.strip()}")
    logs = sh(["docker", "logs", MY_SERVERS[db]])
    line = next((ln for ln in (logs.stdout + logs.stderr).splitlines() if "sample-data: time zone" in ln), "")
    print(f"       init log: {line.strip()}")
    r = my_rows(db, "SET time_zone = 'Asia/Shanghai'; SELECT @@session.time_zone;")
    record(f"{db}: bi_reader can SET time_zone = 'Asia/Shanghai'", r == [("Asia/Shanghai",)], str(r))


# --- data -------------------------------------------------------------------

PG_TYPE = {"text": "STRING", "varchar": "STRING", "bpchar": "STRING", "int2": "INTEGER", "int4": "INTEGER",
           "int8": "INTEGER", "numeric": "DECIMAL", "float4": "DECIMAL", "float8": "DECIMAL", "date": "DATE",
           "timestamp": "DATETIME", "timestamptz": "DATETIME", "bool": "BOOLEAN"}
MY_TYPE = {"longtext": "STRING", "char": "STRING", "varchar": "STRING", "text": "STRING",
           "smallint": "INTEGER", "int": "INTEGER",
           "bigint": "INTEGER", "decimal": "DECIMAL", "double": "DECIMAL", "date": "DATE",
           "datetime": "DATETIME", "timestamp": "DATETIME"}


def check_columns() -> None:
    """Column order, names and the system type (数据模型 §4) on all three databases."""
    pg = pg_rows("SELECT c.relname, a.attname, t.typname FROM pg_attribute a "
                 "JOIN pg_class c ON c.oid = a.attrelid JOIN pg_namespace n ON n.oid = c.relnamespace "
                 "JOIN pg_type t ON t.oid = a.atttypid "
                 "WHERE n.nspname = 'sample' AND a.attnum > 0 AND NOT a.attisdropped AND c.relkind IN ('r', 'v') "
                 "ORDER BY c.relname, a.attnum;")
    column_sql = ("SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE, COLUMN_TYPE FROM information_schema.COLUMNS "
                  "WHERE TABLE_SCHEMA = 'sample' ORDER BY TABLE_NAME, ORDINAL_POSITION;")

    def expected_columns(db):
        return {t: [(c["name"], c.get("systemTypeByEngine", {}).get(db, c["systemType"])) for c in v["columns"]]
                for t, v in EXPECTED["tables"].items()}

    def to_sys_my(dt, ct):
        if dt == "tinyint":
            return "BOOLEAN" if ct == "tinyint(1)" else "INTEGER"
        return MY_TYPE.get(dt, "UNKNOWN")

    got_pg: dict[str, list] = {}
    for t, col, typ in pg:
        got_pg.setdefault(t, []).append((col, PG_TYPE.get(typ, "UNKNOWN")))
    record("pg: tables, columns and system types match expected.json", got_pg == expected_columns("pg"), f"got {got_pg}")
    for db in MY_SERVERS:
        got_my: dict[str, list] = {}
        for t, col, dt, ct in my_rows(db, column_sql):
            if db == "mariadb" and (t, col) == ("products", "spec_json"):
                record("mariadb: JSON alias reported as longtext", dt == "longtext", dt)
            got_my.setdefault(t, []).append((col, to_sys_my(dt, ct)))
        record(f"{db}: tables, columns and system types match expected.json",
               got_my == expected_columns(db), f"got {got_my}")


def check_row_counts() -> None:
    sql = " UNION ALL ".join(f"SELECT '{t}', COUNT(*) FROM sample.{t}" for t in gen.COLUMNS) + ";"
    exp = [(t, EXPECTED["tables"][t]["rows"]) for t in gen.COLUMNS]
    compare("row counts per table", sql, sql, exp)


def check_strings() -> None:
    pg_sql = 'SELECT product_code, product_name, "备注 note" FROM sample.products;'
    my_sql = "SELECT product_code, product_name, `备注 note` FROM sample.products;"
    compare("special strings round-trip (Chinese, spaces, ' \" % _ \\, column `备注 note`)", pg_sql, my_sql,
            [(p[0], p[1], p[6]) for p in gen.PRODUCTS])


def group_sql(dialect: str, key: str, table="sample.sales_orders", where="", extra="") -> str:
    w = f" WHERE {where}" if where else ""
    return (f"SELECT {key} AS k, COUNT(*), SUM(quantity), SUM(amount){extra} FROM {table}{w} "
            f"GROUP BY {key} ORDER BY 1;")


def exp_groups(items, label) -> list[tuple]:
    return [(i[label], i["orders"], i["quantity"], i["amount"]) for i in items]


BUCKET = {
    "year": ("date_trunc('year', {c})::date", "MAKEDATE(YEAR({c}), 1)"),
    "quarter": ("date_trunc('quarter', {c})::date", "MAKEDATE(YEAR({c}), 1) + INTERVAL (QUARTER({c}) - 1) QUARTER"),
    "month": ("date_trunc('month', {c})::date", "DATE({c}) - INTERVAL (DAYOFMONTH({c}) - 1) DAY"),
    "week": ("date_trunc('week', {c})::date", "DATE({c}) - INTERVAL WEEKDAY({c}) DAY"),
    "day": ("date_trunc('day', {c})::date", "DATE({c})"),
}


def check_groups() -> None:
    so = EXPECTED["sales_orders"]
    t = so["totals"]
    sql = "SELECT COUNT(*), SUM(quantity), SUM(amount) FROM sample.sales_orders;"
    compare("totals", sql, sql, [(t["orders"], t["quantity"], t["amount"])])

    nc = so["null_counts"]
    pg_sql = ('SELECT COUNT(*) - COUNT(paid_at), COUNT(*) - COUNT(city), COUNT(*) - COUNT(channel), '
              'COUNT(*) - COUNT(discount), COUNT(*) - COUNT("备注 note") FROM sample.sales_orders;')
    compare("NULL counts", pg_sql, pg_sql.replace('"备注 note"', "`备注 note`"),
            [(nc["paid_at"], nc["city"], nc["channel"], nc["discount"], nc["备注 note"])])

    for col in ("region", "channel", "category"):
        sql = group_sql("", col)
        compare(f"group by {col}", sql, sql, exp_groups(so[f"by_{col}"], col))
    sql = group_sql("", "product_code")
    compare("group by product_code", sql, sql, exp_groups(so["by_product"], "product_code"))

    for grain in ("year", "quarter", "month", "week"):
        pg_k, my_k = (b.format(c="order_date") for b in BUCKET[grain])
        compare(f"order_date by {grain}", group_sql("pg", pg_k), group_sql("my", my_k),
                exp_groups(so[f"by_{grain}"], grain))
    for grain in ("month", "week"):
        pg_k, my_k = (b.format(c="order_time") for b in BUCKET[grain])
        compare(f"order_time (DATETIME) by {grain}", group_sql("pg", pg_k), group_sql("my", my_k),
                exp_groups(so[f"by_{grain}"], grain))
    lo, hi = gen.FOCUS_WEEK
    where = f"order_date >= '{lo}' AND order_date <= '{hi}'"
    pg_k, my_k = (b.format(c="order_date") for b in BUCKET["day"])
    compare("order_date by day, week 2025-12-29..2026-01-04", group_sql("pg", pg_k, where=where),
            group_sql("my", my_k, where=where), exp_groups(so["by_day_focus_week"], "day"))
    # US-23 sample assertions, straight from the PRD
    wk = {i["week"] for i in so["by_week"]}
    record("2026-01-01 falls in week 2025-12-29 (US-23)", "2025-12-29" in wk and "2026-01-01" not in wk)

    # paid_at (timestamptz / TIMESTAMP) in two session time zones
    pw = so["paid_at"]
    lo, hi = pw["window"]
    for tz, my_tz in (("UTC", "+00:00"), ("Asia/Shanghai", "Asia/Shanghai")):
        pg_k, my_k = (b.format(c="paid_at") for b in BUCKET["day"])
        where = f"paid_at >= '{lo} 00:00:00' AND paid_at < TIMESTAMP '{hi} 00:00:00' + INTERVAL '1' DAY"
        compare(f"paid_at by day in {tz}",
                f"SET TIME ZONE '{tz}'; " + group_sql("pg", pg_k, where=where),
                f"SET time_zone = '{my_tz}'; " + group_sql("my", my_k, where=where.replace("INTERVAL '1' DAY",
                                                                                          "INTERVAL 1 DAY")),
                exp_groups(pw["by_day"][tz], "day"))
        pg_k, my_k = (b.format(c="paid_at") for b in BUCKET["month"])
        compare(f"paid_at by month in {tz}",
                f"SET TIME ZONE '{tz}'; " + group_sql("pg", pg_k, where="paid_at IS NOT NULL"),
                f"SET time_zone = '{my_tz}'; " + group_sql("my", my_k, where="paid_at IS NOT NULL"),
                exp_groups(pw["by_month"][tz], "month"))

    rows_ = [(r["order_id"], r["order_time"].replace("T", " ")) for r in so["boundary_rows"]]
    ids = ", ".join(str(r[0]) for r in rows_)
    sql = f"SELECT order_id, CAST(order_time AS CHAR(19)) FROM sample.sales_orders WHERE order_id IN ({ids});"
    compare("boundary rows 2025-12-31 23:59:59 / 2026-01-01 00:00:00", sql.replace("CHAR(19)", "varchar(19)"), sql,
            rows_)
    # order_date and its truncations (US-23), and paid_at as read in each session time zone (US-24)
    grains = ("week", "month", "quarter", "year")
    pg_cols = ", ".join(BUCKET[g][0].format(c="order_date") for g in grains)
    my_cols = ", ".join(BUCKET[g][1].format(c="order_date") for g in grains)
    where = f" FROM sample.sales_orders WHERE order_id IN ({ids});"
    compare("boundary rows: order_date truncated to week / month / quarter / year",
            f"SELECT order_id, order_date, {pg_cols}{where}", f"SELECT order_id, order_date, {my_cols}{where}",
            [(r["order_id"], r["order_date"], *(r["order_date_trunc"][g] for g in grains)) for r in so["boundary_rows"]])
    for tz, my_tz in (("UTC", "+00:00"), ("Asia/Shanghai", "Asia/Shanghai")):
        compare(f"boundary rows: paid_at read in {tz}",
                f"SET TIME ZONE '{tz}'; SELECT order_id, to_char(paid_at, 'YYYY-MM-DD HH24:MI:SS'){where}",
                f"SET time_zone = '{my_tz}'; SELECT order_id, DATE_FORMAT(paid_at, '%Y-%m-%d %H:%i:%s'){where}",
                [(r["order_id"], None if r["paid_at"][tz] is None else r["paid_at"][tz].replace("T", " "))
                 for r in so["boundary_rows"]])


def check_pivots() -> None:
    """Every level of the pivots of expected.json, one GROUP BY each (US-53)."""
    grain = {"order_date": "year", "order_time": "quarter"}

    def key(dimension: str, engine: int) -> str:
        return BUCKET[grain[dimension]][engine].format(c=dimension) if dimension in grain else dimension

    for name, pivot in EXPECTED["sales_orders"]["pivots"].items():
        for level in pivot["levels"]:
            dims = pivot["row_dimensions"][:level["row_dimensions"]]
            if level["by_columns"]:
                dims = dims + pivot["column_dimensions"]
            sqls = []
            for engine in (0, 1):
                keys = [key(d, engine) for d in dims]
                select = ", ".join([*keys, "SUM(amount)", "COUNT(DISTINCT order_date)", "ROUND(AVG(quantity), 10)",
                                    "COUNT(DISTINCT customer_name)"])
                group_by = f" GROUP BY {', '.join(keys)}" if keys else ""
                sqls.append(f"SELECT {select} FROM sample.sales_orders{group_by};")
            compare(f"pivot {name}: {level['row_dimensions']} row dimensions, by columns {level['by_columns']}",
                    sqls[0], MY_AVG_INIT + sqls[1], [tuple(str(v).lower() if isinstance(v, bool) else v for v in r) for r in level["rows"]])


def like_literal(dialect, value: str) -> str:
    esc = value.replace("!", "!!").replace("%", "!%").replace("_", "!_")
    return dialect.string("%" + esc + "%")


def check_filters() -> None:
    pg_d, my_d = gen.Pg(), gen.MySql()
    for f in EXPECTED["sales_orders"]["filters"]:
        col, op, v = f["field"], f["op"], f["value"]
        conds = []
        for d in (pg_d, my_d):
            if op == "CONTAINS":
                conds.append(f"LOWER({col}) LIKE LOWER({like_literal(d, v)}) ESCAPE '!'")
            elif op == "BETWEEN" and col == "order_time":
                conds.append(f"{col} >= '{v[0]} 00:00:00' AND {col} < "
                             + (f"DATE '{v[1]}' + INTERVAL '1' DAY" if d is pg_d else f"DATE '{v[1]}' + INTERVAL 1 DAY"))
            elif op == "BETWEEN":
                conds.append(f"{col} >= '{v[0]}' AND {col} <= '{v[1]}'")
            elif op == "EQ":
                conds.append(f"{col} = {d.value(v)}")
            elif op == "IN":
                conds.append(f"{col} IN ({', '.join(d.value(x) for x in v)})")
            elif op == "IS_NULL":
                conds.append(f"{col} IS NULL")
            elif op == "IS_NOT_NULL":
                conds.append(f"{col} IS NOT NULL")
            else:
                raise ValueError(op)
        base = "SELECT COUNT(*), COALESCE(SUM(quantity), 0), COALESCE(SUM(amount), 0) FROM sample.sales_orders WHERE "
        compare(f"filter {f['name']}", base + conds[0] + ";", base + conds[1] + ";",
                [(f["orders"], f["quantity"], f["amount"])])


def temporal_condition(col: str, date_column: bool, op: str, value) -> str:
    """SQL for a DATE / DATETIME filter of expected.json, written independently of generate.py.

    Same text for all three databases: only literal comparisons. On a DATETIME a date-only value means
    whole days (openapi.yaml Filter); literals are read in the session time zone.
    """
    vals = value if isinstance(value, list) else [value]
    if date_column or any(len(v) != 10 for v in vals):
        lit = [f"'{v.replace('T', ' ')}'" for v in vals]
        sym = {"EQ": "=", "GT": ">", "GTE": ">=", "LT": "<", "LTE": "<="}
        return f"{col} BETWEEN {lit[0]} AND {lit[1]}" if op == "BETWEEN" else f"{col} {sym[op]} {lit[0]}"
    start = [dt.date.fromisoformat(v) for v in vals]
    nxt = [d + dt.timedelta(days=1) for d in start]

    def ts(d) -> str:
        return f"'{d.isoformat()} 00:00:00'"

    return {
        "EQ": f"{col} >= {ts(start[0])} AND {col} < {ts(nxt[0])}",
        "GT": f"{col} >= {ts(nxt[0])}",
        "GTE": f"{col} >= {ts(start[0])}",
        "LT": f"{col} < {ts(start[0])}",
        "LTE": f"{col} < {ts(nxt[0])}",
        "BETWEEN": f"{col} >= {ts(start[0])} AND {col} < {ts(nxt[-1])}",
    }[op]


def check_date_filters() -> None:
    so = EXPECTED["sales_orders"]
    base = "SELECT COUNT(*), COALESCE(SUM(quantity), 0), COALESCE(SUM(amount), 0) FROM sample.sales_orders WHERE "
    for f in so["date_filters"]:
        sql = base + temporal_condition(f["field"], f["field"] == "order_date", f["op"], f["value"]) + ";"
        compare(f"date filter {f['name']}", sql, sql, [(f["orders"], f["quantity"], f["amount"])])
    for f in so["paid_at"]["filters"]:
        sql = base + temporal_condition("paid_at", False, f["op"], f["value"]) + ";"
        for tz, my_tz in (("UTC", "+00:00"), ("Asia/Shanghai", "Asia/Shanghai")):
            e = f[tz]
            compare(f"paid_at filter {f['name']} in {tz}", f"SET TIME ZONE '{tz}'; " + sql,
                    f"SET time_zone = '{my_tz}'; " + sql, [(e["orders"], e["quantity"], e["amount"])])


AVG_COLUMNS = ("quantity", "unit_price", "discount", "amount")
REL_TOL = Decimal("1e-9")  # PRD US-24
# ADR-007: the backend sets this on every MySQL/MariaDB connection; without it MySQL
# keeps only 4 extra decimals for AVG and `/` on exact numbers.
MY_AVG_INIT = "SET SESSION div_precision_increment = 30; "


def rel_diff(a: Decimal | None, b: Decimal | None) -> Decimal:
    """|a - b| / max(|a|, |b|); 0 when both are equal (incl. both 0 or both NULL), inf when only one is NULL."""
    if a is None or b is None:
        return Decimal(0) if a is b else Decimal("Infinity")
    with localcontext() as ctx:
        ctx.prec = 60  # MySQL returns 30 decimals; keep the subtraction exact
        if a == b:
            return Decimal(0)
        return abs(a - b) / max(abs(a), abs(b))


def avg_rows(sql: str, db: str, init: str = MY_AVG_INIT) -> dict:
    """Run `sql` (key, AVG(...) x 4) and return {key: (avg, ...)}."""
    rs = pg_rows(sql) if db == "pg" else my_rows(db, init + sql)
    return {r[0]: tuple(None if c is None else Decimal(c) for c in r[1:]) for r in rs}


def worst(got: dict, want: dict) -> tuple[Decimal, str]:
    """Largest relative difference over all keys and AVG columns, and where it is."""
    if got.keys() != want.keys():
        return Decimal("Infinity"), f"keys {sorted(got)} vs {sorted(want)}"
    w, where = Decimal(0), "-"
    for k in sorted(got):
        for col, a, b in zip(AVG_COLUMNS, got[k], want[k]):
            d = rel_diff(a, b)
            if d > w:
                w, where = d, f"{k} AVG({col}): {a} vs {b}"
    return w, where


def check_avg() -> None:
    """AVG on all three databases, relative error 1e-9 (PRD US-24, ADR-007)."""
    for db in MY_SERVERS:
        r = my_rows(db, "SET SESSION div_precision_increment = 30; SELECT @@SESSION.div_precision_increment;")
        record(f"{db}: bi_reader can SET SESSION div_precision_increment = 30 (ADR-007)", r == [("30",)], str(r))

    so = EXPECTED["sales_orders"]
    measures = ", ".join(f"AVG({c})" for c in AVG_COLUMNS)

    def avgs(item) -> tuple:
        return tuple(None if item[f"avg_{c}"] is None else Decimal(item[f"avg_{c}"]) for c in AVG_COLUMNS)

    def exp(items, label):
        return {i[label]: avgs(i) for i in items}

    pg_month, my_month = (b.format(c="order_date") for b in BUCKET["month"])
    cases = [
        ("no grouping", f"SELECT 'all', {measures} FROM sample.sales_orders;", None,
         {"all": avgs(so["totals"])}),
        ("by region", f"SELECT region, {measures} FROM sample.sales_orders GROUP BY region;", None,
         exp(so["by_region"], "region")),
        ("by month of order_date",
         f"SELECT {pg_month}, {measures} FROM sample.sales_orders GROUP BY 1;",
         f"SELECT {my_month}, {measures} FROM sample.sales_orders GROUP BY 1;",
         exp(so["by_month"], "month")),
    ]
    cols = ", ".join(AVG_COLUMNS)
    for name, pg_sql, my_sql, want in cases:
        try:
            results = {"pg": avg_rows(pg_sql, "pg")}
            results.update({db: avg_rows(my_sql or pg_sql, db) for db in MY_SERVERS})
        except RuntimeError as e:
            record(f"AVG {name}: query", False, str(e))
            continue
        results["expected.json"] = want
        for left, right in combinations(results, 2):
            d, where = worst(results[left], results[right])
            record(f"AVG({cols}) {name}: {left} vs {right} within 1e-9 relative", d <= REL_TOL,
                   f"worst {d:.3e} at {where}")
            print(f"       info: worst {left} vs {right} {d:.3e}")

    # Negative control: the 1e-9 check must catch default precision on both engines.
    sql = f"SELECT region, {measures} FROM sample.sales_orders GROUP BY region;"
    for db in MY_SERVERS:
        try:
            d, where = worst(avg_rows(sql, "pg"), avg_rows(sql, db, init=""))
        except RuntimeError as e:
            d, where = Decimal(0), str(e)
        record(f"AVG by region: {db} with default div_precision_increment differs from PG by > 1e-9 "
               "(the check above is not vacuous)", d > REL_TOL, f"worst {d:.3e} at {where}")
        print(f"       info: default precision worst {d:.3e} at {where}")


def check_slow_view() -> None:
    sql = "SELECT id, label FROM sample.slow_view;"
    for name in ("pg", *MY_SERVERS):
        t0 = time.monotonic()
        r = pg_rows(sql) if name == "pg" else my_rows(name, sql)
        dt = time.monotonic() - t0
        record(f"{name}: slow_view returns 1 row after about 5 s", r == [("1", "slow")] and 4.8 <= dt <= 8.0,
               f"rows={r}, {dt:.1f}s")


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--keep", action="store_true", help="keep the containers running afterwards")
    for db, image in IMAGES.items():
        ap.add_argument(f"--{db}-image", default=image, help=f"default {image}")
    args = ap.parse_args()
    for db in IMAGES:
        IMAGES[db] = getattr(args, f"{db}_image")
    print(f"images: {', '.join(IMAGES.values())}; run {RUN_ID}")
    t0 = time.monotonic()
    try:
        start()
        wait_ready()
        print(f"databases ready after {time.monotonic() - t0:.0f}s")
        check_accounts_pg()
        for db in MY_SERVERS:
            check_accounts_mysql(db)
            check_timezone_mysql(db)
        check_columns()
        check_row_counts()
        check_strings()
        check_groups()
        check_pivots()
        check_filters()
        check_date_filters()
        check_avg()
        check_slow_view()
    except Exception as e:  # noqa: BLE001 - report and clean up
        record("verification aborted", False, str(e))
    finally:
        if args.keep:
            print(f"containers kept: {PG}, {PG_CLI}, {MY_SERVERS}, {MY_CLIENTS} on network {NET}; remove them with\n"
                  f"  docker rm -f -v $(docker ps -aq --filter label={LABEL}) && docker network rm {NET}")
        else:
            cleanup()
    failed = [r for r in RESULTS if not r[1]]
    print(f"\n{len(RESULTS) - len(failed)}/{len(RESULTS)} checks passed in {time.monotonic() - t0:.0f}s")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
