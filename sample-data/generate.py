#!/usr/bin/env python3
"""Generate the sample databases (PostgreSQL + MySQL + MariaDB) and the expected-values file.

Outputs (all committed to the repository):
  pg/10-schema-and-data.sql      schema `sample`, tables, rows, views
  mariadb/10-schema-and-data.sql   database `sample`, same tables and rows
  mysql/10-schema-and-data.sql   database `sample`, same tables and rows
  expected/expected.json         aggregates computed from the same rows

The output depends only on SEED and the definitions below: no current date,
no environment, no third-party packages. Python's `random` module is avoided on
purpose (its non-`random()` methods may change between versions); a small
SplitMix64 generator is used instead.

Usage:
  python3 sample-data/generate.py           # rewrite the files
  python3 sample-data/generate.py --check   # exit 1 if the files are stale
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections import defaultdict
from dataclasses import dataclass
from datetime import date, datetime, timedelta, timezone
from decimal import ROUND_HALF_EVEN, Decimal
from pathlib import Path

GENERATOR_VERSION = 1
SEED = 20261130
START_DATE = date(2024, 7, 1)
END_DATE = date(2026, 6, 30)  # inclusive
SHANGHAI = timezone(timedelta(hours=8))  # Asia/Shanghai, no DST since 1991
FOCUS_WEEK = (date(2025, 12, 29), date(2026, 1, 4))  # 2026-01-01 is a Thursday
PAID_WINDOW = (date(2025, 12, 28), date(2026, 1, 5))
INSERT_BATCH = 500

ROOT = Path(__file__).resolve().parent
PG_OUT = ROOT / "pg" / "10-schema-and-data.sql"
MARIADB_OUT = ROOT / "mariadb" / "10-schema-and-data.sql"
MYSQL_OUT = ROOT / "mysql" / "10-schema-and-data.sql"
EXPECTED_OUT = ROOT / "expected" / "expected.json"

MASK64 = (1 << 64) - 1


class Rng:
    """SplitMix64: tiny, fully specified, identical on every Python version."""

    def __init__(self, seed: int) -> None:
        self.state = seed & MASK64

    def next_u64(self) -> int:
        self.state = (self.state + 0x9E3779B97F4A7C15) & MASK64
        z = self.state
        z = ((z ^ (z >> 30)) * 0xBF58476D1CE4E5B9) & MASK64
        z = ((z ^ (z >> 27)) * 0x94D049BB133111EB) & MASK64
        return z ^ (z >> 31)

    def below(self, n: int) -> int:
        return self.next_u64() % n

    def chance(self, percent: int) -> bool:
        return self.below(100) < percent

    def pick(self, items):
        return items[self.below(len(items))]

    def weighted(self, items, weights):
        r = self.below(sum(weights))
        for item, w in zip(items, weights):
            if r < w:
                return item
            r -= w
        raise AssertionError("unreachable")


# ---------------------------------------------------------------------------
# Reference data. Rules (PRD US-18, US-22):
#  - no two values in a column may differ only by letter case or accents
#    (MySQL's default collation is case- and accent-insensitive, PG is not);
#  - no leading/trailing spaces (MySQL utf8mb4_0900_* collations are NO PAD,
#    but UI trimming would make such rows confusing);
#  - strings cover Chinese, spaces, ' " % _ and one backslash.
# ---------------------------------------------------------------------------

# code, name, manager, opened_on, weight in the fact table
REGIONS = [
    ("EAST", "华东", "王 经理", date(2019, 3, 1), 30),
    ("NORTH", "华北", "李经理", date(2019, 6, 15), 25),
    ("SOUTH", "华南", None, date(2020, 1, 1), 20),
    ("CENTRAL", "华中", "赵 \"老\" 经理", date(2021, 9, 30), 15),
    ("WEST", "西部", "O'Hara", date(2022, 12, 31), 10),
]
CITIES = {
    "EAST": ["上海", "杭州", "南京"],
    "NORTH": ["北京", "天津"],
    "SOUTH": ["广州", "深圳"],
    "CENTRAL": ["武汉", "长沙"],
    "WEST": ["成都", "重庆"],
}

# code, name, category, unit price, is_active, launched_on, note, spec (JSON text), weight
PRODUCTS = [
    ("P001", "机械键盘 K1", "外设", "299.00", True, date(2023, 3, 15), None, '{"switch": "red"}', 12),
    ("P002", 'Mouse "Swift"', "外设", "89.90", True, date(2023, 6, 1), '含双引号 "', '{"dpi": 1600}', 14),
    ("P003", "O'Brien 咖啡杯", "生活", "45.50", True, date(2024, 1, 10), "含单引号 '", None, 10),
    ("P004", "50% 折扣券", "服务", "10.00", True, date(2024, 7, 1), "含百分号 %", None, 9),
    ("P005", "snake_case 贴纸", "生活", "6.80", True, date(2024, 2, 29), "含下划线 _", None, 8),
    ("P006", "snake-case 胶带", "生活", "12.00", True, date(2024, 3, 1), None, None, 7),
    ("P007", "500G 移动硬盘", "存储", "399.00", True, date(2022, 11, 11), None, '{"capacity_gb": 500}', 8),
    ("P008", "100%_纯棉 T恤", "服装", "79.00", True, date(2024, 5, 20), "同时含 % 和 _", None, 9),
    ("P009", "路径 C:\\data 收纳盒", "生活", "25.00", True, date(2025, 1, 1), "含反斜杠 \\", None, 5),
    ("P010", "显示器 27寸", "外设", "1299.00", True, date(2023, 9, 9), None, '{"inch": 27}', 6),
    ("P011", "降噪耳机", "外设", "899.00", False, date(2023, 12, 31), "已停售", None, 4),
    ("P012", "Type-C 数据线 1m", "配件", "19.90", True, None, None, None, 8),
]

CHANNELS = ["线上", "门店", "电话 订购"]
CHANNEL_WEIGHTS = [55, 30, 10]  # remaining 5 % -> NULL
CUSTOMERS = [
    "张三", "李 四", "王_五", "赵%六", "O'Neil", '"Ace" 公司',
    "Chen Wei", "陈伟", "刘洋", "Lucy Liu", "孙 小 美", "周杰",
]
ORDER_NOTES = [
    "加急", '客户说："尽快"', "it's ok", "满 100% 返现", "a_b 测试", "多  个  空格",
    "路径 D:\\tmp", "发票抬头：某某 公司",
]
DISCOUNTS = ["5.00", "10.00", "20.00"]

FEEDBACK = [
    (1, datetime(2026, 1, 2, 9, 30, 0), "示例反馈：页面加载很快"),
    (2, datetime(2026, 3, 15, 18, 5, 0), "It's a writable table for bi_writer"),
]


# ---------------------------------------------------------------------------
# Row generation
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class Order:
    order_id: int
    order_date: date
    order_time: datetime  # naive, business-local time
    paid_at: datetime | None  # aware, UTC
    region: str
    city: str | None
    channel: str | None
    customer_name: str
    product_code: str
    product_name: str
    category: str
    quantity: int
    unit_price: Decimal
    discount: Decimal | None
    amount: Decimal
    is_paid: bool
    note: str | None


def last_day_of_month(d: date) -> bool:
    return (d + timedelta(days=1)).month != d.month


def generate_orders() -> list[Order]:
    rng = Rng(SEED)
    orders: list[Order] = []
    region_items = [r for r in REGIONS]
    region_weights = [r[4] for r in REGIONS]
    product_weights = [p[8] for p in PRODUCTS]
    day = START_DATE
    order_id = 0
    while day <= END_DATE:
        count = 10 + rng.below(11)
        seconds = sorted(rng.below(86400) for _ in range(count))
        if day.day == 1:
            seconds[0] = 0  # exactly midnight on the first day of each month
        if last_day_of_month(day):
            seconds[-1] = 86399  # 23:59:59 on the last day of each month
        for sec in seconds:
            order_id += 1
            order_time = datetime(day.year, day.month, day.day) + timedelta(seconds=sec)
            region = rng.weighted(region_items, region_weights)
            city = None if rng.chance(3) else rng.pick(CITIES[region[0]])
            channel = None if rng.chance(5) else rng.weighted(CHANNELS, CHANNEL_WEIGHTS)
            customer = rng.pick(CUSTOMERS)
            product = rng.weighted(PRODUCTS, product_weights)
            quantity = 10 + rng.below(11) if rng.chance(3) else 1 + rng.below(5)
            unit_price = Decimal(product[3])
            gross = unit_price * quantity
            discount = None
            if rng.chance(25):
                d = Decimal(rng.pick(DISCOUNTS))
                if gross > d * 2:
                    discount = d
            amount = gross - (discount or Decimal("0"))
            is_paid = rng.chance(92)
            paid_at = None
            if is_paid:
                delay = timedelta(seconds=rng.below(3 * 3600 + 1))
                paid_local = (order_time + delay).replace(tzinfo=SHANGHAI)
                paid_at = paid_local.astimezone(timezone.utc)
            note = rng.pick(ORDER_NOTES) if rng.chance(5) else None
            orders.append(Order(
                order_id=order_id, order_date=day, order_time=order_time, paid_at=paid_at,
                region=region[1], city=city, channel=channel, customer_name=customer,
                product_code=product[0], product_name=product[1], category=product[2],
                quantity=quantity, unit_price=unit_price, discount=discount,
                amount=amount.quantize(Decimal("0.01")), is_paid=is_paid, note=note,
            ))
        day += timedelta(days=1)
    return orders


def check_reference_data() -> None:
    def no_case_twins(name: str, values) -> None:
        seen: dict[str, str] = {}
        for v in values:
            if v is None:
                continue
            assert v == v.strip(), f"{name}: leading/trailing space in {v!r}"
            key = v.casefold()
            assert key not in seen or seen[key] == v, f"{name}: {v!r} vs {seen[key]!r} differ only by case"
            seen[key] = v

    no_case_twins("region", [r[1] for r in REGIONS])
    no_case_twins("product_name", [p[1] for p in PRODUCTS])
    no_case_twins("customer_name", CUSTOMERS)
    no_case_twins("channel", CHANNELS)
    no_case_twins("note", ORDER_NOTES + [p[6] for p in PRODUCTS])
    no_case_twins("city", [c for cs in CITIES.values() for c in cs])


# ---------------------------------------------------------------------------
# SQL rendering
# ---------------------------------------------------------------------------

# (column name, PG type, MySQL type, system type per 数据模型 §4)
COLUMNS = {
    "regions": [
        ("region_code", "varchar(10) NOT NULL", "varchar(10) NOT NULL", "STRING"),
        ("region_name", "varchar(20) NOT NULL", "varchar(20) NOT NULL", "STRING"),
        ("manager", "varchar(50)", "varchar(50) NULL", "STRING"),
        ("opened_on", "date NOT NULL", "date NOT NULL", "DATE"),
    ],
    "products": [
        ("product_code", "varchar(10) NOT NULL", "varchar(10) NOT NULL", "STRING"),
        ("product_name", "varchar(100) NOT NULL", "varchar(100) NOT NULL", "STRING"),
        ("category", "varchar(20) NOT NULL", "varchar(20) NOT NULL", "STRING"),
        ("unit_price", "numeric(10,2) NOT NULL", "decimal(10,2) NOT NULL", "DECIMAL"),
        ("is_active", "boolean NOT NULL", "boolean NOT NULL", "BOOLEAN"),
        ("launched_on", "date", "date NULL", "DATE"),
        ("备注 note", "varchar(200)", "varchar(200) NULL", "STRING"),
        ("spec_json", "jsonb", "json NULL", "UNKNOWN"),
    ],
    "sales_orders": [
        ("order_id", "integer NOT NULL", "int NOT NULL", "INTEGER"),
        ("order_date", "date NOT NULL", "date NOT NULL", "DATE"),
        ("order_time", "timestamp NOT NULL", "datetime NOT NULL", "DATETIME"),
        ("paid_at", "timestamptz", "timestamp NULL", "DATETIME_TZ"),
        ("region", "varchar(20) NOT NULL", "varchar(20) NOT NULL", "STRING"),
        ("city", "varchar(20)", "varchar(20) NULL", "STRING"),
        ("channel", "varchar(20)", "varchar(20) NULL", "STRING"),
        ("customer_name", "varchar(50) NOT NULL", "varchar(50) NOT NULL", "STRING"),
        ("product_code", "varchar(10) NOT NULL", "varchar(10) NOT NULL", "STRING"),
        ("product_name", "varchar(100) NOT NULL", "varchar(100) NOT NULL", "STRING"),
        ("category", "varchar(20) NOT NULL", "varchar(20) NOT NULL", "STRING"),
        ("quantity", "integer NOT NULL", "int NOT NULL", "INTEGER"),
        ("unit_price", "numeric(10,2) NOT NULL", "decimal(10,2) NOT NULL", "DECIMAL"),
        ("discount", "numeric(10,2)", "decimal(10,2) NULL", "DECIMAL"),
        ("amount", "numeric(12,2) NOT NULL", "decimal(12,2) NOT NULL", "DECIMAL"),
        ("is_paid", "boolean NOT NULL", "boolean NOT NULL", "BOOLEAN"),
        ("备注 note", "varchar(200)", "varchar(200) NULL", "STRING"),
    ],
    "feedback": [
        ("id", "integer NOT NULL", "int NOT NULL", "INTEGER"),
        ("created_at", "timestamp NOT NULL", "datetime NOT NULL", "DATETIME"),
        ("content", "varchar(200) NOT NULL", "varchar(200) NOT NULL", "STRING"),
    ],
}
PRIMARY_KEYS = {"regions": "region_code", "products": "product_code", "sales_orders": "order_id", "feedback": "id"}
SLOW_VIEW_COLUMNS = [("id", "INTEGER"), ("label", "STRING")]

# What the read-only check (US-12, ADR-006) must report for each account created by
# pg/20-accounts.sh and the corresponding MySQL and MariaDB scripts. Keep in sync with those scripts and verify.py.
ACCOUNTS = {
    engine: {
        "reader": {"username": "bi_reader", "level": "READ_ONLY", "findingCount": 0},
        "writer": {"username": "bi_writer", "level": "WRITABLE", "findingCount": 1,
                   "writableTables": ["sample.feedback"]},
        "superuser": {"username": su, "level": "SUPERUSER"},
    }
    for engine, su in (("pg", "postgres"), ("mysql", "root"), ("mariadb", "root"))
}


class Dialect:
    name: str

    def ident(self, s: str) -> str:
        raise NotImplementedError

    def string(self, s: str) -> str:
        raise NotImplementedError

    def boolean(self, b: bool) -> str:
        return "TRUE" if b else "FALSE"

    def value(self, v) -> str:
        if v is None:
            return "NULL"
        if isinstance(v, bool):
            return self.boolean(v)
        if isinstance(v, (int, Decimal)):
            return str(v)
        if isinstance(v, datetime):
            if v.tzinfo is not None:
                return self.instant(v)
            return f"'{v:%Y-%m-%d %H:%M:%S}'"
        if isinstance(v, date):
            return f"'{v:%Y-%m-%d}'"
        if isinstance(v, str):
            return self.string(v)
        raise TypeError(type(v))

    def instant(self, v: datetime) -> str:
        raise NotImplementedError


class Pg(Dialect):
    name = "pg"

    def ident(self, s: str) -> str:
        return '"' + s.replace('"', '""') + '"'

    def string(self, s: str) -> str:
        # standard_conforming_strings = on (default): backslash is literal
        return "'" + s.replace("'", "''") + "'"

    def instant(self, v: datetime) -> str:
        return f"'{v.astimezone(timezone.utc):%Y-%m-%d %H:%M:%S}+00'"


class MySql(Dialect):
    name = "mysql"

    def ident(self, s: str) -> str:
        return "`" + s.replace("`", "``") + "`"

    def string(self, s: str) -> str:
        # default sql_mode has no NO_BACKSLASH_ESCAPES: escape the backslash
        return "'" + s.replace("\\", "\\\\").replace("'", "''") + "'"

    def instant(self, v: datetime) -> str:
        # the script sets time_zone = '+00:00' first, so this literal is UTC
        return f"'{v.astimezone(timezone.utc):%Y-%m-%d %H:%M:%S}'"


class MariaDb(MySql):
    name = "mariadb"


def table_rows(orders: list[Order]) -> dict[str, list[tuple]]:
    return {
        "regions": [(r[0], r[1], r[2], r[3]) for r in REGIONS],
        "products": [(p[0], p[1], p[2], Decimal(p[3]), p[4], p[5], p[6], p[7]) for p in PRODUCTS],
        "sales_orders": [
            (o.order_id, o.order_date, o.order_time, o.paid_at, o.region, o.city, o.channel,
             o.customer_name, o.product_code, o.product_name, o.category, o.quantity,
             o.unit_price, o.discount, o.amount, o.is_paid, o.note)
            for o in orders
        ],
        "feedback": FEEDBACK,
    }


HEADER = """\
-- GENERATED by sample-data/generate.py (generator v{v}, seed {seed}). Do not edit by hand:
-- change generate.py, run `python3 sample-data/generate.py`, commit both.
"""


def render(dialect: Dialect, rows: dict[str, list[tuple]]) -> str:
    out: list[str] = [HEADER.format(v=GENERATOR_VERSION, seed=SEED)]
    pg = dialect.name == "pg"
    if pg:
        out.append("SET client_encoding = 'UTF8';\nSET standard_conforming_strings = on;\n")
        out.append("CREATE SCHEMA sample;\n")
        qual = "sample."
    else:
        out.append("SET NAMES utf8mb4;\nSET time_zone = '+00:00';\n")
        out.append("CREATE DATABASE IF NOT EXISTS sample;\n")
        collation = "utf8mb4_unicode_ci" if dialect.name == "mariadb" else "utf8mb4_0900_ai_ci"
        out.append(f"ALTER DATABASE sample CHARACTER SET utf8mb4 COLLATE {collation};\n")
        out.append("USE sample;\n")
        qual = ""
    for table, cols in COLUMNS.items():
        defs = [f"  {dialect.ident(c)} {pt if pg else mt}" for c, pt, mt, _ in cols]
        defs.append(f"  PRIMARY KEY ({dialect.ident(PRIMARY_KEYS[table])})")
        suffix = "" if pg else " ENGINE=InnoDB"
        out.append(f"\nCREATE TABLE {qual}{table} (\n" + ",\n".join(defs) + f"\n){suffix};\n")
    for table, cols in COLUMNS.items():
        col_list = ", ".join(dialect.ident(c[0]) for c in cols)
        data = rows[table]
        for i in range(0, len(data), INSERT_BATCH):
            batch = data[i:i + INSERT_BATCH]
            values = ",\n".join("(" + ", ".join(dialect.value(v) for v in row) + ")" for row in batch)
            out.append(f"\nINSERT INTO {qual}{table} ({col_list}) VALUES\n{values};\n")
    # Slow view for the timeout test (PRD US-26): one row, sleeps about 5 s once.
    if pg:
        out.append(
            "\n-- pg_sleep in FROM runs exactly once per query\n"
            "CREATE VIEW sample.slow_view AS\n"
            "  SELECT 1 AS id, 'slow'::varchar(10) AS label FROM pg_sleep(5);\n"
        )
        out.append("\nANALYZE sample.regions, sample.products, sample.sales_orders, sample.feedback;\n")
    else:
        out.append(
            "\n-- single-row source, so SLEEP in WHERE runs exactly once per query\n"
            "CREATE VIEW slow_view AS\n"
            "  SELECT 1 AS id, CAST('slow' AS CHAR(10)) AS label FROM DUAL WHERE SLEEP(5) = 0;\n"
        )
        out.append("\nANALYZE TABLE regions, products, sales_orders, feedback;\n")
    return "".join(out)


# ---------------------------------------------------------------------------
# Expected values
# ---------------------------------------------------------------------------

def money(d: Decimal) -> str:
    return f"{d.quantize(Decimal('0.01'))}"


def avg(total: Decimal, n: int) -> str | None:
    """Exact mean rounded to 10 decimals; None when there is nothing to average (SQL AVG of no rows)."""
    if n == 0:
        return None
    return f"{(total / n).quantize(Decimal('1e-10'), rounding=ROUND_HALF_EVEN)}"


def avg_fields(orders) -> dict:
    """AVG of each numeric measure column, as SQL computes it (NULLs skipped: discount is nullable).

    Rounded to 10 decimals, so the rounding error is at most 5e-11; compare with
    relative error 1e-9 (PRD US-24, ADR-007).
    """
    discounts = [o.discount for o in orders if o.discount is not None]
    return {
        "avg_quantity": avg(Decimal(sum(o.quantity for o in orders)), len(orders)),
        "avg_unit_price": avg(sum((o.unit_price for o in orders), Decimal("0")), len(orders)),
        "avg_discount": avg(sum(discounts, Decimal("0")), len(discounts)),
        "avg_amount": avg(sum((o.amount for o in orders), Decimal("0")), len(orders)),
    }


def week_start(d: date) -> date:
    return d - timedelta(days=d.weekday())  # Monday


def month_start(d: date) -> date:
    return d.replace(day=1)


def quarter_start(d: date) -> date:
    return date(d.year, 3 * ((d.month - 1) // 3) + 1, 1)


def year_start(d: date) -> date:
    return date(d.year, 1, 1)


def group(orders, key):
    acc: dict = defaultdict(list)
    for o in orders:
        acc[key(o)].append(o)
    keys = sorted((k for k in acc if k is not None), key=lambda k: (str(k)))
    if None in acc:
        keys.append(None)  # NULL group last
    return [(k, acc[k]) for k in keys]


def grouped_json(orders, key, label, with_avg=False):
    result = []
    for k, members in group(orders, key):
        item = {label: (k.isoformat() if isinstance(k, date) else k), **summary(members)}
        if with_avg:
            item.update(avg_fields(members))
        result.append(item)
    return result


# Pivot tables (US-53): row dimensions, column dimensions; every one has the measures of `pivot_json`.
PIVOTS = {
    # Both kinds of NULL group; every subtotal row covers several rows and columns.
    "region_city_channel": (
        [("region", lambda o: o.region), ("city", lambda o: o.city)],
        [("channel", lambda o: o.channel)],
    ),
    # Keys that sort the same on every database (ASCII codes, dates): for row order, paging and `limit`.
    "product_year_quarter": (
        [("product_code", lambda o: o.product_code), ("order_date", lambda o: year_start(o.order_date))],
        [("order_time", lambda o: quarter_start(o.order_date))],
    ),
    # Two levels of subtotals and two column dimensions: a value in the wrong column must show.
    "region_city_year_by_paid_channel": (
        [("region", lambda o: o.region), ("city", lambda o: o.city), ("order_date", lambda o: year_start(o.order_date))],
        [("is_paid", lambda o: o.is_paid), ("channel", lambda o: o.channel)],
    ),
}


def pivot_json(orders, row_dims, column_dims) -> dict:
    """Every level a pivot table can show, each computed from the orders and never from another level."""
    def level(row_count: int, by_columns: bool) -> dict:
        keys = [k for _, k in row_dims[:row_count]] + ([k for _, k in column_dims] if by_columns else [])
        groups = defaultdict(list)
        for o in orders:
            groups[tuple(k(o) for k in keys)].append(o)
        return {
            "row_dimensions": row_count,
            "by_columns": by_columns,
            "rows": [
                [*(k.isoformat() if isinstance(k, date) else k for k in key),
                 money(sum((o.amount for o in groups[key]), Decimal("0"))),
                 len({o.order_date for o in groups[key]}),
                 avg(Decimal(sum(o.quantity for o in groups[key])), len(groups[key])),
                 len({o.customer_name for o in groups[key]})]
                for key in sorted(groups, key=lambda key: [(k is None, str(k)) for k in key])
            ],
        }

    return {
        "row_dimensions": [name for name, _ in row_dims],
        "column_dimensions": [name for name, _ in column_dims],
        "measures": ["sum_amount", "distinct_order_date", "avg_quantity", "distinct_customer_name"],
        "levels": [level(n, by) for n in range(len(row_dims), -1, -1) for by in (True, False)],
    }


def contains(haystack: str | None, needle: str) -> bool:
    return haystack is not None and needle.lower() in haystack.lower()


def summary(orders) -> dict:
    return {
        "orders": len(orders),
        "quantity": sum(o.quantity for o in orders),
        "amount": money(sum((o.amount for o in orders), Decimal("0"))),
    }


def local_naive(v: datetime | None, tz) -> datetime | None:
    """A UTC instant as the wall-clock time of `tz` (what a session in that time zone reads)."""
    return None if v is None else v.astimezone(tz).replace(tzinfo=None)


def trunc_json(d: date) -> dict:
    return {"week": week_start(d).isoformat(), "month": month_start(d).isoformat(),
            "quarter": quarter_start(d).isoformat(), "year": year_start(d).isoformat()}


def date_predicate(op: str, value):
    """Filter on a DATE column (openapi.yaml Filter): plain comparison, BETWEEN inclusive."""
    v = [date.fromisoformat(x) for x in (value if isinstance(value, list) else [value])]
    return {
        "EQ": lambda d: d == v[0], "GT": lambda d: d > v[0], "GTE": lambda d: d >= v[0],
        "LT": lambda d: d < v[0], "LTE": lambda d: d <= v[0], "BETWEEN": lambda d: v[0] <= d <= v[1],
    }[op]


def datetime_predicate(op: str, value):
    """Filter on a DATETIME column (openapi.yaml Filter, PRD US-24).

    A date-only value means whole days: EQ d -> [d, d+1); GT d -> >= d+1; GTE d -> >= d;
    LT d -> < d; LTE d -> < d+1; BETWEEN [a, b] -> [a, b+1). A date-time value is compared
    literally and BETWEEN includes both ends. Values are wall-clock times of the session time zone.
    """
    raw = value if isinstance(value, list) else [value]
    if all(len(x) == 10 for x in raw):
        start = [datetime.fromisoformat(x) for x in raw]
        nxt = [s + timedelta(days=1) for s in start]
        return {
            "EQ": lambda t: start[0] <= t < nxt[0], "GT": lambda t: t >= nxt[0], "GTE": lambda t: t >= start[0],
            "LT": lambda t: t < start[0], "LTE": lambda t: t < nxt[0], "BETWEEN": lambda t: start[0] <= t < nxt[-1],
        }[op]
    v = [datetime.fromisoformat(x) for x in raw]
    return {
        "EQ": lambda t: t == v[0], "GT": lambda t: t > v[0], "GTE": lambda t: t >= v[0],
        "LT": lambda t: t < v[0], "LTE": lambda t: t <= v[0], "BETWEEN": lambda t: v[0] <= t <= v[1],
    }[op]


# Date / date-time comparisons on order_date (DATE) and order_time (DATETIME, no time zone): the
# result does not depend on the session time zone. Kept out of `filters` on purpose: consumers of
# `filters` (#94's PgSqlGenerationIT) bind every value as a string and know only six operators.
DATE_FILTERS = [
    ("order_date_eq_new_year", "order_date", "EQ", "2026-01-01", None),
    ("order_date_gt_new_years_eve", "order_date", "GT", "2025-12-31", None),
    ("order_date_lte_new_years_eve", "order_date", "LTE", "2025-12-31", None),
    ("order_time_eq_new_year_day", "order_time", "EQ", "2026-01-01",
     "date-only value on DATETIME: [2026-01-01 00:00:00, 2026-01-02 00:00:00); includes the 00:00:00 boundary row"),
    ("order_time_gt_new_years_eve_day", "order_time", "GT", "2025-12-31",
     "date-only GT: >= 2026-01-01 00:00:00"),
    ("order_time_lte_new_years_eve_day", "order_time", "LTE", "2025-12-31",
     "date-only LTE: < 2026-01-01 00:00:00; includes the 23:59:59 boundary row"),
    ("order_time_lt_new_year_day", "order_time", "LT", "2026-01-01",
     "date-only LT: < 2026-01-01 00:00:00 (same rows as order_time_lte_new_years_eve_day)"),
    ("order_time_between_new_years_eve_day", "order_time", "BETWEEN", ["2025-12-31", "2025-12-31"],
     "date-only BETWEEN on one day: >= 2025-12-31 00:00:00 AND < 2026-01-01 00:00:00"),
    ("order_time_gte_new_year_midnight", "order_time", "GTE", "2026-01-01T00:00:00",
     "date-time value, compared literally"),
    ("order_time_gt_new_years_eve_last_second", "order_time", "GT", "2025-12-31T23:59:59",
     "date-time value: excludes 2025-12-31 23:59:59 (same rows as order_time_gte_new_year_midnight)"),
    ("order_time_between_boundary_seconds", "order_time", "BETWEEN", ["2025-12-31T23:59:59", "2026-01-01T00:00:00"],
     "date-time BETWEEN, both ends inclusive: exactly the two boundary_rows"),
]

# Filters on paid_at (timestamptz / TIMESTAMP): values are wall-clock times of the datasource
# time zone, so each case has one result per session time zone (PRD US-24, #96).
PAID_AT_FILTERS = [
    ("paid_at_eq_new_year_day", "EQ", "2026-01-01", "date-only: the whole day 2026-01-01 in the session time zone"),
    ("paid_at_between_focus_week", "BETWEEN", ["2025-12-29", "2026-01-04"],
     ">= 2025-12-29 00:00:00 AND < 2026-01-05 00:00:00 in the session time zone"),
    ("paid_at_lt_2026", "LT", "2026-01-01", "date-only LT: < 2026-01-01 00:00:00 in the session time zone"),
    ("paid_at_gte_new_year_midnight", "GTE", "2026-01-01T00:00:00", "date-time value in the session time zone"),
]
PAID_AT_ZONES = (("UTC", timezone.utc), ("Asia/Shanghai", SHANGHAI))


def build_expected(orders: list[Order], rows: dict[str, list[tuple]]) -> dict:
    def local_paid(o: Order, tz) -> date | None:
        return None if o.paid_at is None else o.paid_at.astimezone(tz).date()

    def paid_by_day(tz):
        lo, hi = PAID_WINDOW
        sel = [o for o in orders if o.paid_at is not None and lo <= local_paid(o, tz) <= hi]
        return grouped_json(sel, lambda o: local_paid(o, tz), "day")

    def paid_by_month(tz):
        sel = [o for o in orders if o.paid_at is not None]
        return grouped_json(sel, lambda o: month_start(local_paid(o, tz)), "month")

    wk_lo, wk_hi = FOCUS_WEEK
    filters = [
        {
            "name": "product_name_contains_50pct",
            "description": "product_name CONTAINS '50%' (escaped %, case-insensitive); must not match '500G 移动硬盘'",
            "field": "product_name", "op": "CONTAINS", "value": "50%",
            **summary([o for o in orders if contains(o.product_name, "50%")]),
        },
        {
            "name": "product_name_contains_snake_case",
            "description": "product_name CONTAINS 'snake_case' (escaped _); must not match 'snake-case 胶带'",
            "field": "product_name", "op": "CONTAINS", "value": "snake_case",
            **summary([o for o in orders if contains(o.product_name, "snake_case")]),
        },
        {
            "name": "product_name_contains_quote",
            "field": "product_name", "op": "CONTAINS", "value": "O'Brien",
            **summary([o for o in orders if contains(o.product_name, "O'Brien")]),
        },
        {
            "name": "product_name_contains_backslash",
            "field": "product_name", "op": "CONTAINS", "value": "C:\\data",
            **summary([o for o in orders if contains(o.product_name, "C:\\data")]),
        },
        {
            "name": "product_name_contains_lowercase_mouse",
            "description": "case-insensitive CONTAINS (PRD US-22)",
            "field": "product_name", "op": "CONTAINS", "value": "mouse",
            **summary([o for o in orders if contains(o.product_name, "mouse")]),
        },
        {
            "name": "order_date_between_focus_week",
            "field": "order_date", "op": "BETWEEN", "value": [wk_lo.isoformat(), wk_hi.isoformat()],
            **summary([o for o in orders if wk_lo <= o.order_date <= wk_hi]),
        },
        {
            "name": "order_time_between_focus_week",
            "description": "DATETIME range, both ends inclusive: >= 2025-12-29 00:00:00 AND < 2026-01-05 00:00:00",
            "field": "order_time", "op": "BETWEEN", "value": [wk_lo.isoformat(), wk_hi.isoformat()],
            **summary([o for o in orders if wk_lo <= o.order_time.date() <= wk_hi]),
        },
        {
            "name": "region_eq_east",
            "field": "region", "op": "EQ", "value": "华东",
            **summary([o for o in orders if o.region == "华东"]),
        },
        {
            "name": "region_in_east_north",
            "field": "region", "op": "IN", "value": ["华东", "华北"],
            **summary([o for o in orders if o.region in ("华东", "华北")]),
        },
        {
            "name": "is_paid_true",
            "field": "is_paid", "op": "EQ", "value": True,
            **summary([o for o in orders if o.is_paid]),
        },
        {
            "name": "channel_is_null",
            "field": "channel", "op": "IS_NULL", "value": None,
            **summary([o for o in orders if o.channel is None]),
        },
        {
            "name": "channel_is_not_null",
            "field": "channel", "op": "IS_NOT_NULL", "value": None,
            **summary([o for o in orders if o.channel is not None]),
        },
    ]

    date_filters = []
    for name, field, op, value, description in DATE_FILTERS:
        pred = date_predicate(op, value) if field == "order_date" else datetime_predicate(op, value)
        item = {"name": name, **({"description": description} if description else {}),
                "field": field, "op": op, "value": value}
        date_filters.append({**item, **summary([o for o in orders if pred(getattr(o, field))])})

    paid_filters = []
    for name, op, value, description in PAID_AT_FILTERS:
        pred = datetime_predicate(op, value)
        paid_filters.append({
            "name": name, "description": description, "field": "paid_at", "op": op, "value": value,
            **{zone: summary([o for o in orders if o.paid_at is not None and pred(local_naive(o.paid_at, tz))])
               for zone, tz in PAID_AT_ZONES},
        })

    tables = {}
    for t, cols in COLUMNS.items():
        tables[t] = {
            "rows": len(rows[t]),
            "columns": [{"name": c, "systemType": st.replace("DATETIME_TZ", "DATETIME"), "tzAware": st == "DATETIME_TZ"}
                        for c, _, _, st in cols],
        }
    # MariaDB reports the JSON alias as LONGTEXT in information_schema.
    spec = next(c for c in tables["products"]["columns"] if c["name"] == "spec_json")
    spec["systemTypeByEngine"] = {"mariadb": "STRING"}
    tables["slow_view"] = {
        "rows": 1, "view": True, "sleepSeconds": 5,
        "columns": [{"name": c, "systemType": st, "tzAware": False} for c, st in SLOW_VIEW_COLUMNS],
    }

    first_last = [
        {
            "order_id": o.order_id, "order_time": o.order_time.isoformat(),
            "order_date": o.order_date.isoformat(),
            "order_date_trunc": trunc_json(o.order_date),
            "paid_at": {name: (None if o.paid_at is None else local_naive(o.paid_at, tz).isoformat())
                        for name, tz in PAID_AT_ZONES},
        }
        for o in orders
        if o.order_time.time().isoformat() in ("00:00:00", "23:59:59")
        and o.order_date in (date(2025, 12, 31), date(2026, 1, 1))
    ]

    return {
        "_readme": "Generated by sample-data/generate.py. See sample-data/README.md for the meaning of each key.",
        "generator": {"version": GENERATOR_VERSION, "seed": SEED},
        "schema": {"pg": "sample", "mysql": "sample", "mariadb": "sample"},
        "accounts": ACCOUNTS,
        "tables": tables,
        "sales_orders": {
            "date_range": [START_DATE.isoformat(), END_DATE.isoformat()],
            "totals": {**summary(orders), **avg_fields(orders)},
            "null_counts": {
                "paid_at": sum(o.paid_at is None for o in orders),
                "city": sum(o.city is None for o in orders),
                "channel": sum(o.channel is None for o in orders),
                "discount": sum(o.discount is None for o in orders),
                "备注 note": sum(o.note is None for o in orders),
            },
            "boundary_rows": first_last,
            "by_region": grouped_json(orders, lambda o: o.region, "region", with_avg=True),
            "by_channel": grouped_json(orders, lambda o: o.channel, "channel"),
            "by_category": grouped_json(orders, lambda o: o.category, "category"),
            "by_product": grouped_json(orders, lambda o: o.product_code, "product_code"),
            "by_year": grouped_json(orders, lambda o: year_start(o.order_date), "year"),
            "by_quarter": grouped_json(orders, lambda o: quarter_start(o.order_date), "quarter"),
            "by_month": grouped_json(orders, lambda o: month_start(o.order_date), "month", with_avg=True),
            "by_week": grouped_json(orders, lambda o: week_start(o.order_date), "week"),
            "by_day_focus_week": grouped_json(
                [o for o in orders if wk_lo <= o.order_date <= wk_hi], lambda o: o.order_date, "day"),
            "paid_at": {
                "window": [PAID_WINDOW[0].isoformat(), PAID_WINDOW[1].isoformat()],
                "by_day": {"UTC": paid_by_day(timezone.utc), "Asia/Shanghai": paid_by_day(SHANGHAI)},
                "by_month": {"UTC": paid_by_month(timezone.utc), "Asia/Shanghai": paid_by_month(SHANGHAI)},
                "filters": paid_filters,
            },
            "filters": filters,
            "date_filters": date_filters,
            "pivots": {name: pivot_json(orders, *dims) for name, dims in PIVOTS.items()},
        },
    }


# ---------------------------------------------------------------------------

def dump_expected(expected: dict) -> str:
    """Indented JSON, with each row of a pivot level on one line."""
    lines: list[str] = []
    for pivot in expected["sales_orders"]["pivots"].values():
        for level in pivot["levels"]:
            first = len(lines)
            lines.extend(json.dumps(row, ensure_ascii=False) for row in level["rows"])
            level["rows"] = [f"@row{i}@" for i in range(first, len(lines))]
    text = json.dumps(expected, ensure_ascii=False, indent=2) + "\n"
    return re.sub(r'"@row(\d+)@"', lambda m: lines[int(m[1])], text)


def outputs() -> dict[Path, str]:
    check_reference_data()
    orders = generate_orders()
    assert len(orders) >= 10000, f"fact table too small: {len(orders)}"
    focus = [o for o in orders if FOCUS_WEEK[0] <= o.order_date <= FOCUS_WEEK[1]]
    assert len({o.order_date for o in focus}) == 7, "every day of the focus week needs orders"
    rows = table_rows(orders)
    expected = build_expected(orders, rows)
    # Every paid_at filter must give a different summary per session time zone, otherwise it cannot
    # catch a datasource that ignores its zone. Order counts alone may coincide (paid_at_between_focus_week
    # is 96 / 96), so consumers must compare orders, quantity and amount together (README).
    for f in expected["sales_orders"]["paid_at"]["filters"]:
        assert f["UTC"] != f["Asia/Shanghai"], f"{f['name']}: same result in UTC and Asia/Shanghai"
    return {
        PG_OUT: render(Pg(), rows),
        MARIADB_OUT: render(MariaDb(), rows),
        MYSQL_OUT: render(MySql(), rows),
        EXPECTED_OUT: dump_expected(expected),
    }


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--check", action="store_true", help="fail if committed files differ from a fresh generation")
    args = ap.parse_args()
    stale = []
    for path, content in outputs().items():
        if args.check:
            if not path.exists() or path.read_text(encoding="utf-8") != content:
                stale.append(path)
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8", newline="\n")
            print(f"wrote {path.relative_to(ROOT.parent)} ({len(content.encode('utf-8'))} bytes)")
    if stale:
        for p in stale:
            print(f"stale: {p.relative_to(ROOT.parent)}", file=sys.stderr)
        print("run: python3 sample-data/generate.py", file=sys.stderr)
        return 1
    if args.check:
        print("sample-data: generated files are up to date")
    return 0


if __name__ == "__main__":
    sys.exit(main())
