#!/usr/bin/env python3
"""Seed the demo content of CR-001 through the public REST API (docs/06-变更/CR-001-演示数据.md).

    python3 scripts/seed_demo.py [--base-url URL] [--env-file PATH] [--dry-run]
                                 [--purge [--yes]] [--reset-demo-passwords]
                                 [--allow-remote [--allow-insecure-http]]

Creates 4 users, 2 datasources, 5 datasets, 22 charts, 3 dashboards (9 global filters) and 4 reports as
the admin and as `demo-editor`, so every resource goes through the same validation as one built in the
UI. Re-running is safe: every manifest item is looked up by type + exact name + expected owner,
unfinished steps are completed, and items that were changed by hand are reported, never overwritten
(CR-001 §3.5 "完成判据").

A new datasource can only be used by admins (CR-007), so finishing one includes granting it to the demo
editors; a missing grant is added again, other grants stay. A datasource that is open to all editors is
left alone and only mentioned, and one that deviates from the manifest is not granted to anybody.

New charts and dashboards may be visible to their owner and the admins only (R-10), so the ones created
in this run are opened to every user, charts before the dashboards that show them. Existing ones are
never opened: a restricted one is reported as a deviation.

A new report is a draft (#680). The ones created in this run are published, three to every user and one to
`demo-viewer` only. The visibility of an existing one is compared and reported, never changed; what its
template looks like is not checked.

Whatever this run creates is shown to other people, so it must not be built on data that is not the demo data any more.
When a datasource deviates from the manifest, or a dataset reads something else (another SQL, table or datasource), it is
reported and everything still missing on top of it is skipped: datasets, charts, dashboards (through any of their
charts or filters) and reports (through any of their datasets). What exists already is left as it is.

`--purge` lists the manifest resources (type + exact name + expected owner, users U1～U4 by
username) and the prefixed resources that are not in the manifest; only with `--yes` (and without
`--dry-run`) it deletes the manifest ones, reports → dashboards → charts → datasets → datasources → users.
Prefixed resources outside the manifest are never deleted. A 409 prints the referrers and the run
ends with exit code 1.

Configuration comes from the process environment first, then from `--env-file` (default: the
repository's `.env`). Passwords are never accepted on the command line and never printed.

Exit codes: 0 every manifest item is done (`--purge`: every manifest resource found was deleted, or
only listed); 1 some item failed, was skipped, is duplicated or deviates from the manifest (`--purge`:
some manifest resource could not be deleted); 2 configuration or pre-flight check failed and no write
request was sent.

Python 3.9+ standard library only (macOS ships 3.9.6).
"""
from __future__ import annotations

import argparse
import getpass
import http.cookiejar
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_ENV_FILE = ROOT / ".env"

REQUEST_TIMEOUT_SECONDS = 30
SYNC_TIMEOUT_SECONDS = 120
SYNC_POLL_SECONDS = 1.0
# POST /api/datasources/{id}/sync runs synchronously for up to BI_SYNC_TIMEOUT_SECONDS (120) on the server
SYNC_REQUEST_TIMEOUT_SECONDS = 150
PAGE_SIZE = 100
# Fixed list order for every lookup (#235): the server default is `updatedAt` desc, so a resource edited
# while we page could move across a page boundary and be skipped. `createdAt` never changes, and ties
# are broken by `id` asc on the server (openapi.yaml `sort`); every list endpoint allows `createdAt`.
LIST_SORT = "createdAt,asc"

# ====================================================================================================
# Manifest (CR-001 §2). Pure data: the engine below never hard-codes a resource.
# ====================================================================================================

PREFIX = "演示-"
USER_PREFIX = "demo-"
ADMIN = "A"  # owner = BI_ADMIN_USERNAME
EDITOR = "E"  # owner = demo-editor (U1)
EDITOR_USER_KEY = "U1"
EDITOR_USERNAME = "demo-editor"


class Col:
    """Placeholder for a field ID, resolved by `columnName` from the dataset detail at run time.

    A chart has one dataset; a report may have several, so its fields name theirs (manifest key)."""

    __slots__ = ("name", "dataset")

    def __init__(self, name: str, dataset: str = "") -> None:
        self.name = name
        self.dataset = dataset

    def __repr__(self) -> str:
        return f"Col({self.name!r}, {self.dataset!r})" if self.dataset else f"Col({self.name!r})"


class Ds:
    """Placeholder for a dataset ID in a report template, resolved by manifest key at run time."""

    __slots__ = ("key",)

    def __init__(self, key: str) -> None:
        self.key = key

    def __repr__(self) -> str:
        return f"Ds({self.key!r})"


USERS: List[Dict[str, Any]] = [
    {"key": "U1", "username": "demo-editor", "displayName": "演示编辑者甲", "role": "EDITOR", "enabled": True},
    {"key": "U2", "username": "demo-editor2", "displayName": "演示编辑者乙", "role": "EDITOR", "enabled": True},
    {"key": "U3", "username": "demo-viewer", "displayName": "演示查看者", "role": "VIEWER", "enabled": True},
    {"key": "U4", "username": "demo-disabled", "displayName": "演示停用账号", "role": "VIEWER", "enabled": False},
]

DATASOURCES: List[Dict[str, Any]] = [
    {
        "key": "S1", "name": "演示-示例库（PG）", "type": "POSTGRESQL", "host": "sample-pg", "port": 5432,
        "database": "sample", "username": "bi_reader", "timezone": "UTC",
        "passwordVar": "SAMPLE_PG_READER_PASSWORD",
        "description": "本资源展示：PG 只读账号接入（只读检测 READ_ONLY）、创建后自动同步元数据；时区 UTC。",
    },
    {
        "key": "S2", "name": "演示-示例库（MySQL）", "type": "MYSQL", "host": "sample-mysql", "port": 3306,
        "database": "sample", "username": "bi_reader", "timezone": "Asia/Shanghai",
        "passwordVar": "SAMPLE_MYSQL_READER_PASSWORD",
        "description": "本资源展示：MySQL 连接器、数据源时区 Asia/Shanghai（与 PG 的 UTC 对照）。",
    },
]

# D1 / D2 field settings (CR-001 §2.4), applied with one PUT right after creation.
SALES_FIELD_EDITS: Dict[str, Dict[str, Any]] = {
    "order_id": {"displayName": "订单号", "role": "DIMENSION", "defaultAggregation": None},
    "order_date": {"displayName": "下单日期"},
    "order_time": {"hidden": True},
    "paid_at": {"displayName": "付款时间"},
    "region": {"displayName": "区域"},
    "city": {"displayName": "城市"},
    "channel": {"displayName": "渠道"},
    "customer_name": {"displayName": "客户"},
    "product_code": {"hidden": True},
    "product_name": {"displayName": "商品"},
    "category": {"displayName": "品类"},
    "quantity": {"displayName": "数量"},
    "unit_price": {"displayName": "单价", "defaultAggregation": "AVG"},
    "discount": {"displayName": "折扣"},
    "amount": {"displayName": "销售额", "description": "订单实付金额（元）"},
    "is_paid": {"displayName": "已付款"},
    "备注 note": {"displayName": "备注"},
}

D4_SQL = (
    "SELECT o.order_date, o.region, r.manager, o.category, o.amount,\n"
    "  CASE WHEN o.amount >= 1000 THEN '大单' ELSE '普通单' END AS order_size\n"
    'FROM "sample"."sales_orders" o\n'
    'JOIN "sample"."regions" r ON r.region_name = o.region'
)
D5_SQL = (
    "SELECT DATE_FORMAT(order_date, '%Y-%m') AS ym, channel, COUNT(*) AS orders, SUM(amount) AS amount\n"
    "FROM sales_orders\n"
    "GROUP BY DATE_FORMAT(order_date, '%Y-%m'), channel"
)

DATASETS: List[Dict[str, Any]] = [
    {
        "key": "D1", "name": "演示-销售订单（PG）", "owner": ADMIN, "kind": "TABLE", "datasource": "S1",
        "schema": "sample", "table": "sales_orders", "fieldEdits": SALES_FIELD_EDITS,
        "description": "本资源展示：单表数据集；字段元数据编辑（中文显示名、订单号改为维度、单价默认平均、隐藏字段、字段描述）。",
    },
    {
        "key": "D2", "name": "演示-销售订单（MySQL）", "owner": ADMIN, "kind": "TABLE", "datasource": "S2",
        "schema": "sample", "table": "sales_orders", "fieldEdits": SALES_FIELD_EDITS,
        "description": "本资源展示：MySQL 上的同一张表，与 PG 版跨库对比。",
    },
    {
        "key": "D3", "name": "演示-商品（编辑者）", "owner": EDITOR, "kind": "TABLE", "datasource": "S1",
        "schema": "sample", "table": "products",
        "description": "本资源展示：编辑者自建单表数据集；字段保持默认值，spec_json 为 UNKNOWN 类型、默认隐藏。",
    },
    {
        "key": "D4", "name": "演示-订单与区域经理（SQL·PG）", "owner": ADMIN, "kind": "SQL", "datasource": "S1",
        "sql": D4_SQL, "columns": ["order_date", "region", "manager", "category", "amount", "order_size"],
        "description": "本资源展示：SQL 数据集（JOIN、CASE、带 schema 的表名）；编辑者看不到 SQL 文本；华南经理为空。",
    },
    {
        "key": "D5", "name": "演示-月度渠道汇总（SQL·MySQL）", "owner": ADMIN, "kind": "SQL", "datasource": "S2",
        "sql": D5_SQL, "columns": ["ym", "channel", "orders", "amount"],
        "description": "本资源展示：MySQL 方言的 SQL 数据集（GROUP BY、DATE_FORMAT）；渠道有空值分组。",
    },
]


def _m(col: str, agg: str) -> Dict[str, Any]:
    return {"fieldId": Col(col), "aggregation": agg}


def _d(col: str, grain: Optional[str] = None) -> Dict[str, Any]:
    out: Dict[str, Any] = {"fieldId": Col(col)}
    if grain:
        out["timeGrain"] = grain
    return out


def _f(col: str, op: str, *values: Any) -> Dict[str, Any]:
    return {"fieldId": Col(col), "operator": op, "values": list(values)}


def _s(col: str, direction: str, agg: Optional[str] = None) -> Dict[str, Any]:
    out: Dict[str, Any] = {"fieldId": Col(col), "direction": direction}
    if agg:
        out["aggregation"] = agg
    return out


def _cols(*names: str) -> List[Dict[str, Any]]:
    return [{"fieldId": Col(n)} for n in names]


YEAR_2025 = _f("order_date", "BETWEEN", "2025-01-01", "2025-12-31")
KPI_2025 = {"measures": [_m("amount", "SUM")], "filters": [YEAR_2025], "options": {"target": 4000000}}
PAID_MONTHLY = {
    "dimensions": [_d("paid_at", "MONTH")], "measures": [_m("amount", "SUM")], "series": [],
    "filters": [_f("paid_at", "IS_NOT_NULL")], "sorts": [],
    "options": {"area": False, "stacked": False, "smooth": False, "showPoints": True, "showLegend": True},
}

CHARTS: List[Dict[str, Any]] = [
    {"key": "C01", "name": "演示-2025 年销售额", "owner": ADMIN, "dataset": "D1", "type": "KPI", "spec": KPI_2025,
     "description": "本资源展示：指标卡与目标值、达成率（图表自带 2025 年条件，达成率约 100.2%）。"},
    {"key": "C02", "name": "演示-订单数", "owner": ADMIN, "dataset": "D1", "type": "KPI",
     "spec": {"measures": [_m("order_id", "COUNT")], "filters": [], "options": {}},
     "description": "本资源展示：指标卡；对改成维度的字段计数。"},
    {"key": "C03", "name": "演示-各区域销售额", "owner": ADMIN, "dataset": "D1", "type": "BAR",
     "spec": {"dimensions": [_d("region")], "measures": [_m("amount", "SUM")], "series": [], "filters": [],
              "sorts": [], "options": {"orientation": "VERTICAL", "stacking": "GROUPED", "showLegend": True,
                                       "showLabels": True}},
     "description": "本资源展示：柱状图与数值标签（与用户手册 §5 同口径）；同时被两个仪表盘引用。"},
    {"key": "C04", "name": "演示-月度销售趋势", "owner": ADMIN, "dataset": "D1", "type": "LINE",
     "spec": {"dimensions": [_d("order_date", "MONTH")], "measures": [_m("amount", "SUM")], "series": [],
              "filters": [], "sorts": [], "options": {"area": False, "stacked": False, "smooth": True,
                                                      "showPoints": True, "showLegend": True}},
     "description": "本资源展示：平滑折线图、月粒度；日期维度默认按时间升序。"},
    {"key": "C05", "name": "演示-渠道销售占比", "owner": ADMIN, "dataset": "D1", "type": "PIE",
     "spec": {"dimensions": [_d("channel")], "measures": [_m("amount", "SUM")], "filters": [],
              "options": {"donut": False, "showPercent": True}},
     "description": "本资源展示：饼图与百分比；渠道空值切片。"},
    {"key": "C06", "name": "演示-订单明细", "owner": ADMIN, "dataset": "D1", "type": "TABLE",
     "spec": {"mode": "DETAIL",
              "columns": _cols("order_id", "order_date", "paid_at", "region", "city", "customer_name",
                               "product_name", "quantity", "amount", "is_paid"),
              "dimensions": [], "measures": [], "filters": [],
              "sorts": [_s("order_date", "DESC"), _s("order_id", "DESC")], "options": {"pageSize": 50}},
     "description": "本资源展示：明细表、超过行数上限时截断提示、多键排序、布尔值显示为是/否。"},
    {"key": "C07", "name": "演示-商品销售额前 5", "owner": ADMIN, "dataset": "D1", "type": "BAR",
     "spec": {"dimensions": [_d("product_name")], "measures": [_m("amount", "SUM")], "series": [], "filters": [],
              "sorts": [_s("amount", "DESC", "SUM")], "limit": 5,
              "options": {"orientation": "HORIZONTAL", "stacking": "GROUPED", "showLegend": True,
                          "showLabels": True}},
     "description": "本资源展示：横向柱状图；按度量降序只显示前 5 条。"},
    {"key": "C08", "name": "演示-各区域分渠道销售额（堆叠）", "owner": EDITOR, "dataset": "D1", "type": "BAR",
     "spec": {"dimensions": [_d("region")], "measures": [_m("amount", "SUM")], "series": [_d("channel")],
              "filters": [], "sorts": [], "options": {"orientation": "VERTICAL", "stacking": "STACKED",
                                                      "showLegend": True, "showLabels": False}},
     "description": "本资源展示：系列维度与堆叠柱状图；编辑者使用管理员的数据集。"},
    {"key": "C09", "name": "演示-品类订单数与数量（不含服务、配件）", "owner": EDITOR, "dataset": "D1", "type": "BAR",
     "spec": {"dimensions": [_d("category")], "measures": [_m("order_id", "COUNT"), _m("quantity", "SUM")],
              "series": [], "filters": [_f("category", "NOT_IN", "服务", "配件")], "sorts": [],
              "options": {"orientation": "VERTICAL", "stacking": "GROUPED", "showLegend": True,
                          "showLabels": False}},
     "description": "本资源展示：多度量分组柱状图；NOT_IN 运算符。"},
    {"key": "C10", "name": "演示-各区域季度销售额（堆叠面积）", "owner": EDITOR, "dataset": "D1", "type": "LINE",
     "spec": {"dimensions": [_d("order_date", "QUARTER")], "measures": [_m("amount", "SUM")],
              "series": [_d("region")], "filters": [], "sorts": [],
              "options": {"area": True, "stacked": True, "smooth": False, "showPoints": True, "showLegend": True}},
     "description": "本资源展示：堆叠面积图；季粒度。"},
    {"key": "C11", "name": "演示-跨年各周订单数", "owner": EDITOR, "dataset": "D1", "type": "LINE",
     "spec": {"dimensions": [_d("order_date", "WEEK")], "measures": [_m("order_id", "COUNT")], "series": [],
              "filters": [_f("order_date", "BETWEEN", "2025-11-01", "2026-02-28")], "sorts": [],
              "options": {"area": False, "stacked": False, "smooth": False, "showPoints": True,
                          "showLegend": True}},
     "description": "本资源展示：周粒度（周从周一开始，跨年周）；日期筛选；显示数据点。"},
    {"key": "C12", "name": "演示-品类销售占比（环图）", "owner": EDITOR, "dataset": "D1", "type": "PIE",
     "spec": {"dimensions": [_d("category")], "measures": [_m("amount", "SUM")], "filters": [],
              "options": {"donut": True, "showPercent": True}},
     "description": "本资源展示：环图。"},
    {"key": "C13", "name": "演示-区域年度汇总", "owner": EDITOR, "dataset": "D1", "type": "TABLE",
     "spec": {"mode": "AGGREGATE", "columns": [], "dimensions": [_d("region"), _d("order_date", "YEAR")],
              "measures": [_m("amount", "SUM"), _m("unit_price", "AVG"), _m("customer_name", "COUNT_DISTINCT")],
              "filters": [], "sorts": [_s("region", "ASC"), _s("order_date", "ASC")], "options": {"pageSize": 20}},
     "description": "本资源展示：汇总表、年粒度、多种聚合；度量列头带聚合名。"},
    {"key": "C14", "name": "演示-华东华南已付款大单", "owner": EDITOR, "dataset": "D1", "type": "BAR",
     "spec": {"dimensions": [_d("city")], "measures": [_m("amount", "SUM")], "series": [],
              "filters": [_f("region", "IN", "华东", "华南"), _f("is_paid", "EQ", True),
                          _f("amount", "GTE", 1000)],
              "sorts": [_s("amount", "DESC", "SUM")], "limit": 10,
              "options": {"orientation": "VERTICAL", "stacking": "GROUPED", "showLegend": True,
                          "showLabels": False}},
     "description": "本资源展示：图表级筛选，多个条件之间是 AND；放在仪表盘上时与全局筛选也是 AND。"},
    {"key": "C15", "name": "演示-商品清单", "owner": EDITOR, "dataset": "D3", "type": "TABLE",
     "spec": {"mode": "DETAIL",
              "columns": _cols("product_code", "product_name", "category", "unit_price", "is_active",
                               "launched_on", "spec_json"),
              "dimensions": [], "measures": [], "filters": [], "sorts": [], "options": {"pageSize": 20}},
     "description": "本资源展示：编辑者用自己的数据集；空值显示「—」；隐藏字段仍可用于图表；UNKNOWN 列显示「[不支持的类型]」。"},
    {"key": "C16", "name": "演示-区域经理业绩（SQL）", "owner": ADMIN, "dataset": "D4", "type": "BAR",
     "spec": {"dimensions": [_d("manager")], "measures": [_m("amount", "SUM")], "series": [_d("order_size")],
              "filters": [], "sorts": [], "options": {"orientation": "VERTICAL", "stacking": "STACKED",
                                                      "showLegend": True, "showLabels": False}},
     "description": "本资源展示：用 SQL 数据集做图表；不同数据集的图表不受全局筛选器影响。"},
    {"key": "C17", "name": "演示-月度渠道汇总（SQL·MySQL）", "owner": ADMIN, "dataset": "D5", "type": "TABLE",
     "spec": {"mode": "DETAIL", "columns": _cols("ym", "channel", "orders", "amount"), "dimensions": [],
              "measures": [], "filters": [], "sorts": [_s("ym", "ASC")], "options": {"pageSize": 20}},
     "description": "本资源展示：MySQL 的 SQL 数据集。"},
    {"key": "C18", "name": "演示-2025 年销售额（MySQL）", "owner": ADMIN, "dataset": "D2", "type": "KPI",
     "spec": KPI_2025,
     "description": "本资源展示：跨库一致，数值和达成率都与 PG 版相同。"},
    {"key": "C19", "name": "演示-付款月度销售额（PG·UTC）", "owner": ADMIN, "dataset": "D1", "type": "LINE",
     "spec": PAID_MONTHLY,
     "description": "本资源展示：带时区的字段按数据源时区（UTC）截断；IS_NOT_NULL 去掉未付款订单。"},
    {"key": "C20", "name": "演示-付款月度销售额（MySQL·北京时间）", "owner": ADMIN, "dataset": "D2", "type": "LINE",
     "spec": PAID_MONTHLY,
     "description": "本资源展示：与 UTC 版对照，月边界附近的订单落到不同月份。"},
    {"key": "C21", "name": "演示-未付款订单数（可删除）", "owner": ADMIN, "dataset": "D1", "type": "KPI",
     "spec": {"measures": [_m("order_id", "COUNT")], "filters": [_f("paid_at", "IS_NULL")],
              "options": {}},
     "description": "本资源展示：IS_NULL 运算符；没有被引用，可以直接删除，重跑脚本会补建。"},
    {"key": "C22", "name": "演示-名称含「50%」的商品", "owner": EDITOR, "dataset": "D3", "type": "TABLE",
     "spec": {"mode": "DETAIL", "columns": _cols("product_code", "product_name"), "dimensions": [],
              "measures": [], "filters": [_f("product_name", "CONTAINS", "50%")], "sorts": [],
              "options": {"pageSize": 20}},
     "description": "本资源展示：CONTAINS 把 % 当普通字符匹配（命中「50% 折扣券」，不命中「500G 移动硬盘」）。"},
]


def _li(chart: str, x: int, y: int, w: int, h: int) -> Dict[str, Any]:
    return {"chart": chart, "x": x, "y": y, "w": w, "h": h}


def _flt(fid: str, name: str, ftype: str, dataset: str, column: str, multiple: bool = False,
         excluded: Tuple[str, ...] = (), defaults: Tuple[Any, ...] = ()) -> Dict[str, Any]:
    return {"id": fid, "name": name, "type": ftype, "dataset": dataset, "column": column,
            "multiple": multiple, "excluded": list(excluded), "defaultValues": list(defaults)}


DASHBOARDS: List[Dict[str, Any]] = [
    {
        "key": "DB1", "name": "演示-销售总览", "owner": ADMIN,
        "description": "本资源展示：单选、多选、日期范围筛选器，默认值与重置，作用范围；SQL 数据集图表不受影响。",
        "layout": [_li("C01", 0, 0, 3, 3), _li("C02", 3, 0, 3, 3), _li("C03", 0, 3, 6, 7), _li("C04", 6, 3, 6, 7),
                   _li("C05", 0, 10, 6, 7), _li("C16", 6, 10, 6, 7), _li("C06", 0, 17, 12, 9)],
        "filters": [
            _flt("demo-region", "区域", "SELECT", "D1", "region"),
            _flt("demo-date", "下单日期", "DATE_RANGE", "D1", "order_date", excluded=("C01",),
                 defaults=("2025-01-01", "2025-12-31")),
            _flt("demo-channel", "渠道", "SELECT", "D1", "channel", multiple=True, excluded=("C05",)),
        ],
    },
    {
        "key": "DB2", "name": "演示-区域与品类分析", "owner": EDITOR,
        "description": "本资源展示：编辑者的仪表盘放入别人的图表；多选默认值、布尔筛选器、作用范围。",
        "layout": [_li("C08", 0, 0, 6, 7), _li("C09", 6, 0, 6, 7), _li("C10", 0, 7, 6, 7), _li("C11", 6, 7, 6, 7),
                   _li("C12", 0, 14, 6, 7), _li("C13", 6, 14, 6, 7), _li("C14", 0, 21, 6, 7),
                   _li("C03", 6, 21, 6, 7), _li("C15", 0, 28, 6, 7), _li("C22", 6, 28, 6, 7)],
        "filters": [
            _flt("demo-region-multi", "区域", "SELECT", "D1", "region", multiple=True, defaults=("华东", "华北")),
            _flt("demo-paid", "已付款", "SELECT", "D1", "is_paid", defaults=(True,)),
            _flt("demo-category", "品类", "SELECT", "D1", "category", excluded=("C12",)),
        ],
    },
    {
        "key": "DB3", "name": "演示-跨库与 SQL 数据集", "owner": ADMIN,
        "description": "本资源展示：两个筛选器分别绑定 PG、MySQL 数据集，各管各的图表；DATETIME 字段的日期范围按数据源时区理解。",
        "layout": [_li("C01", 0, 0, 3, 3), _li("C18", 3, 0, 3, 3), _li("C19", 0, 3, 6, 7), _li("C20", 6, 3, 6, 7),
                   _li("C17", 0, 10, 6, 8), _li("C07", 6, 10, 6, 8)],
        "filters": [
            _flt("demo-region-pg", "区域（PG）", "SELECT", "D1", "region"),
            _flt("demo-region-mysql", "区域（MySQL）", "SELECT", "D2", "region"),
            _flt("demo-paid-date-mysql", "付款日期（MySQL·北京时间）", "DATE_RANGE", "D2", "paid_at"),
        ],
    },
]

# ---------- reports (#680) ----------
#
# The four typical reports T1～T4 of CR-008 (docs/03-设计/report-samples/README.md "四张表样"). Sources, bindings,
# parents and formulas are those of the contract samples, whose numbers were checked on all three databases;
# test_seed_demo.py compares them. Only the looks (styles, conditions, widths, page) are added here. There is no demo
# dataset on `regions`: T1 takes the choices of its parameter from D1, T3 region and manager from D4, so an environment
# with the older demo content only gets reports.

HEADER = {"bold": True, "backgroundColor": "#DDEBF7"}
SUBTOTAL = {"bold": True, "backgroundColor": "#F2F2F2"}
RIGHT = {"align": "RIGHT"}
TITLE = {"align": "CENTER", "bold": True, "fontSize": 16}
MONEY = {"numberFormat": {"type": "DECIMAL", "decimals": 2}}
PERCENT = {"numberFormat": {"type": "PERCENT", "decimals": 1}}
RED, GREEN, YELLOW = "#C00000", "#C6EFCE", "#FFEB9C"


def _cell(at: str, content: Dict[str, Any], *styles: Dict[str, Any], **extra: Any) -> Dict[str, Any]:
    """Cell `at` ("B3") with the ID `c-b3`; `styles` are merged, `parent` is the cell of the left parent or ""."""
    row, column = int(at[1:]), ord(at[0]) - ord("A") + 1
    out: Dict[str, Any] = {"id": f"c-{at.lower()}", "row": row, "column": column}
    parent = extra.pop("parent", None)
    if parent is not None:
        out["leftParent"] = {"mode": "CELL", "cellId": f"c-{parent.lower()}"} if parent else {"mode": "NONE"}
    out.update(extra)
    style = {k: v for part in styles for k, v in part.items()}
    if style:
        out["style"] = style
    out["content"] = content
    return out


def _text(text: str) -> Dict[str, Any]:
    return {"type": "TEXT", "text": text}


def _headers(labels: str, first: str = "A") -> List[Dict[str, Any]]:
    """Header cells of row 2 next to each other, one per word of `labels`; `>` in front: above numbers."""
    return [_cell(f"{chr(ord(first) + i)}2", _text(label.lstrip(">")), HEADER, RIGHT if label[0] == ">" else {})
            for i, label in enumerate(labels.split())]


def _bind(kind: str, source: str, field: Col, **extra: Any) -> Dict[str, Any]:
    return {"type": kind, "sourceId": source, "fieldId": field, **extra}


def _agg(source: str, field: Col, aggregation: str = "SUM") -> Dict[str, Any]:
    return _bind("AGGREGATE", source, field, aggregation=aggregation)


def _formula(expression: str) -> Dict[str, Any]:
    return {"type": "FORMULA", "expression": expression}


def _when(operator: str, *values: Any, **style: Any) -> Dict[str, Any]:
    out: Dict[str, Any] = {"operator": operator, "style": style}
    if values:
        out["values"] = list(values)
    return out


def _between(field: Col, start: str, end: str) -> Dict[str, Any]:
    return {"fieldId": field, "operator": "BETWEEN", "values": [start, end]}


def _source(sid: str, name: str, dataset: str, *filters: Dict[str, Any], **extra: Any) -> Dict[str, Any]:
    return {"id": sid, "name": name, "datasetId": Ds(dataset), "filters": list(filters), **extra}


def _widths(*widths: int) -> List[Dict[str, Any]]:
    return [{"column": i, "width": w} for i, w in enumerate(widths, 1)]


def _d1(column: str) -> Col:
    return Col(column, "D1")


AMOUNT, REGION, CITY, CUSTOMER = _d1("amount"), _d1("region"), _d1("city"), _d1("customer_name")
ORDER_ID, ORDER_DATE = _d1("order_id"), _d1("order_date")
DROP = _when("LT", 0, color=RED, bold=True)

T1_TEMPLATE: Dict[str, Any] = {
    "templateVersion": 1, "rowCount": 5, "columnCount": 5,
    "parameters": [
        {"id": "p-month", "name": "月份", "type": "MONTH", "required": True,
         "defaultValue": {"mode": "FIXED", "value": "2026-06"}},
        {"id": "p-region", "name": "区域", "type": "SINGLE_SELECT", "valueType": "STRING", "required": True,
         "optionSource": {"datasetId": Ds("D1"), "fieldId": REGION}, "defaultValue": {"mode": "FIXED", "value": "华东"}},
    ],
    "columnWidths": _widths(100, 110, 120, 140, 130),
    "page": {"orientation": "PORTRAIT"},
    "sources": [_source("s1", "订单", "D1",
                        {"fieldId": ORDER_DATE, "operator": "BETWEEN", "parameterId": "p-month"},
                        {"fieldId": REGION, "operator": "EQ", "parameterId": "p-region"})],
    "cells": [
        _cell("A1", {"type": "TEXT", "text": "", "parts": [
            {"type": "PARAMETER", "parameterId": "p-region"}, {"type": "LITERAL", "text": " "},
            {"type": "PARAMETER", "parameterId": "p-month"}, {"type": "LITERAL", "text": " 订单明细"}]},
              TITLE, columnSpan=5),
        *_headers("城市 >订单号 日期 客户 >金额"),
        _cell("A3", _bind("GROUP", "s1", CITY, direction="ASC"), expand="DOWN"),
        _cell("B3", _bind("DETAIL", "s1", ORDER_ID, sorts=[{"fieldId": ORDER_DATE, "direction": "ASC"},
                                                           {"fieldId": ORDER_ID, "direction": "ASC"}]), expand="DOWN"),
        _cell("C3", _bind("VALUE", "s1", ORDER_DATE)),
        _cell("D3", _bind("VALUE", "s1", CUSTOMER)),
        _cell("E3", _bind("VALUE", "s1", AMOUNT), MONEY),
        _cell("B4", _text("小计"), SUBTOTAL),
        _cell("D4", _agg("s1", CUSTOMER, "COUNT_DISTINCT"), SUBTOTAL, parent="A3"),
        _cell("E4", _agg("s1", AMOUNT), MONEY, SUBTOTAL, parent="A3"),
        _cell("A5", _text("总计"), HEADER),
        _cell("D5", _agg("s1", CUSTOMER, "COUNT_DISTINCT"), HEADER),
        _cell("E5", _agg("s1", AMOUNT), MONEY, HEADER),
    ],
}

T2_TEMPLATE: Dict[str, Any] = {
    "templateVersion": 1, "rowCount": 5, "columnCount": 4,
    "columnWidths": _widths(80, 100, 120, 130),
    "sources": [_source("s1", "订单", "D1")],
    "cells": [
        _cell("A1", _text("各区域、城市分季度销售额"), TITLE, columnSpan=4),
        *_headers("区域 城市"),
        _cell("C2", _bind("GROUP", "s1", ORDER_DATE, timeGrain="QUARTER", direction="ASC"), HEADER, RIGHT,
              expand="RIGHT"),
        _cell("D2", _text("合计"), HEADER, RIGHT),
        _cell("A3", _bind("GROUP", "s1", REGION, direction="ASC"), expand="DOWN"),
        _cell("B3", _bind("GROUP", "s1", CITY, direction="ASC"), expand="DOWN"),
        _cell("C3", _agg("s1", AMOUNT), MONEY,
              conditions=[_when("GTE", 100000, backgroundColor=GREEN), _when("LT", 30000, color=RED)]),
        _cell("D3", _agg("s1", AMOUNT), MONEY),
        _cell("B4", _text("小计"), SUBTOTAL),
        _cell("C4", _agg("s1", AMOUNT), MONEY, SUBTOTAL, parent="A3"),
        _cell("D4", _agg("s1", AMOUNT), MONEY, SUBTOTAL, parent="A3"),
        _cell("A5", _text("总计"), HEADER),
        _cell("C5", _agg("s1", AMOUNT), MONEY, HEADER),
        _cell("D5", _agg("s1", AMOUNT), MONEY, HEADER),
    ],
}

T3_LINKS = [{"fieldId": REGION, "cellId": "c-a3"}]
T3_CHANGE = [DROP, _when("GTE", 0.2, backgroundColor=GREEN)]
T3_TEMPLATE: Dict[str, Any] = {
    "templateVersion": 1, "rowCount": 4, "columnCount": 7,
    "columnWidths": _widths(90, 150, 130, 130, 90, 90, 90),
    "sources": [
        _source("r", "区域", "D4"),
        _source("cur", "本月", "D1", _between(ORDER_DATE, "2026-06-01", "2026-06-30"), links=T3_LINKS),
        _source("prev", "上月", "D1", _between(ORDER_DATE, "2026-05-01", "2026-05-31"), links=T3_LINKS),
    ],
    "cells": [
        _cell("A1", _text("区域经营对比"), TITLE, columnSpan=7),
        *_headers("区域 负责人 >本月 >上月 >环比 >占比 >客户数"),
        _cell("A3", _bind("GROUP", "r", Col("region", "D4"), direction="ASC"), expand="DOWN"),
        _cell("B3", _bind("VALUE", "r", Col("manager", "D4")), conditions=[_when("IS_EMPTY", backgroundColor=YELLOW)]),
        _cell("C3", _agg("cur", AMOUNT), MONEY),
        _cell("D3", _agg("prev", AMOUNT), MONEY),
        _cell("E3", _formula("{c-c3} / {c-d3} - 1"), PERCENT, conditions=T3_CHANGE),
        _cell("F3", _formula("{c-c3} / {c-c4}"), PERCENT),
        _cell("G3", _agg("cur", CUSTOMER, "COUNT_DISTINCT")),
        _cell("A4", _text("合计"), SUBTOTAL),
        _cell("C4", _agg("cur", AMOUNT), MONEY, SUBTOTAL),
        _cell("D4", _agg("prev", AMOUNT), MONEY, SUBTOTAL),
        _cell("E4", _formula("{c-c4} / {c-d4} - 1"), PERCENT, SUBTOTAL, conditions=T3_CHANGE),
        _cell("G4", _agg("cur", CUSTOMER, "COUNT_DISTINCT"), SUBTOTAL),
    ],
}

T4_TEMPLATE: Dict[str, Any] = {
    "templateVersion": 1, "rowCount": 4, "columnCount": 8,
    "columnWidths": _widths(140, 130, 90, 130, 80, 90, 130, 90),
    "sources": [_source("s1", "订单", "D1", _between(ORDER_DATE, "2026-01-01", "2026-12-31"))],
    "cells": [
        _cell("A1", _text("销售额"), HEADER),
        _cell("B1", _agg("s1", AMOUNT), MONEY, {"bold": True, "fontSize": 14}),
        _cell("D1", _text("订单数"), HEADER),
        _cell("E1", _agg("s1", ORDER_ID, "COUNT"), {"bold": True, "fontSize": 14}),
        *_headers("月份 >销售额 >环比 >累计"),
        *_headers("品类 >销售额 >占比", first="F"),
        _cell("A3", _bind("GROUP", "s1", ORDER_DATE, timeGrain="MONTH", direction="ASC"), expand="DOWN"),
        _cell("B3", _agg("s1", AMOUNT), MONEY),
        _cell("C3", _formula("{c-b3} / PREV_PERIOD({c-b3}) - 1"), PERCENT, conditions=[DROP]),
        _cell("D3", _formula("RUNNING({c-b3})"), MONEY),
        _cell("F3", _bind("GROUP", "s1", _d1("category"), direction="ASC"), expand="DOWN", parent=""),
        _cell("G3", _agg("s1", AMOUNT), MONEY),
        _cell("H3", _formula("{c-g3} / {c-b1}"), PERCENT),
        _cell("A4", _text("制表人：报表组")),
    ],
}

# `visibleTo`: keys of the users that the new report is shared with; empty = every user.
REPORTS: List[Dict[str, Any]] = [
    {"key": "R1", "name": "演示-订单明细带小计", "owner": EDITOR, "visibleTo": [], "sample": "t1-with-parameter",
     "template": T1_TEMPLATE,
     "description": "本资源展示：表样 T1，按城市分组的明细带小计、总计；月份和区域两个参数，标题里插入参数；纵向打印。"},
    {"key": "R2", "name": "演示-城市季度销售额交叉表", "owner": ADMIN, "visibleTo": [], "sample": "t2-crosstab",
     "template": T2_TEMPLATE,
     "description": "本资源展示：表样 T2，行（区域、城市）和列（季度）双向展开；条件格式：满 10 万底色变绿，不到 3 万显示红字。"},
    {"key": "R3", "name": "演示-区域经营对比", "owner": ADMIN, "visibleTo": [], "sample": "t3-multi-source",
     "template": T3_TEMPLATE,
     "description": "本资源展示：表样 T3，同一张表三个来源按区域关联（负责人来自 SQL 数据集），环比和占比公式；"
                    "条件格式：环比下降显示红字加粗，涨 20% 以上底色变绿，没有负责人的格子底色变黄。"},
    {"key": "R4", "name": "演示-经营月报（指定用户）", "owner": EDITOR, "visibleTo": ["U3"], "sample": "t4-monthly-page",
     "template": T4_TEMPLATE,
     "description": "本资源展示：表样 T4，指标、月度趋势（环比、累计）和品类占比在一页；条件格式：环比下降显示红字加粗；"
                    "只发布给 demo-viewer，另外只有所有者和管理员能看。"},
]

# ====================================================================================================
# Configuration (.env subset, CR-001 §3.5)
# ====================================================================================================

ENV_KEYS = ("BI_HTTP_PORT", "BI_ADMIN_USERNAME", "BI_ADMIN_PASSWORD", "SAMPLE_PG_READER_PASSWORD",
            "SAMPLE_MYSQL_READER_PASSWORD", "DEMO_USER_PASSWORD")
ENV_KEY_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
LOCAL_HOSTS = ("localhost", "127.0.0.1", "::1")


class ConfigError(Exception):
    """Configuration or pre-flight problem: exit code 2, nothing was written."""


def parse_env_text(text: str) -> Dict[str, str]:
    """Strict subset of Compose `.env`: `KEY=VALUE` lines, `#` comment lines; no quotes, no `$`.

    `KEY= # note` (only a comment after the `=`) reads as an empty value, as in Compose. Values with
    quotes, `$` or a trailing inline comment are returned as-is and rejected by `env_value_problem`.

    Only the keys in ENV_KEYS are returned; anything else is ignored unchecked.
    """
    out: Dict[str, str] = {}
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, raw = line.split("=", 1)
        key = key.strip()
        # Compose: whitespace + `#` starts an inline comment, so `KEY= # note` is an empty value
        value = "" if re.match(r"\s+#", raw) else raw.strip()
        if ENV_KEY_RE.match(key) and key in ENV_KEYS:
            out[key] = value
    return out


def env_value_problem(value: str) -> Optional[str]:
    """Why a `.env` value cannot be read safely by this parser (None = fine)."""
    if value[:1] in ("'", '"'):
        return "以引号开头"
    if "$" in value:
        return "含 $"
    if re.search(r"\s#", value):
        return "含行内注释（空白后跟 #）"
    return None


def demo_password_problem(password: str) -> Optional[str]:
    """US-05 password rule plus the `change-me` placeholder check (CR-001 Q3)."""
    if password.startswith("change-me"):
        return "仍是示例值（以 change-me 开头）"
    if not 8 <= len(password) <= 64:
        return "长度须为 8～64 个字符"
    if len(password.encode("utf-8")) > 72:
        return "UTF-8 编码后不能超过 72 字节"
    if not re.search(r"[A-Za-z]", password) or not re.search(r"[0-9]", password):
        return "须同时包含 ASCII 字母和数字"
    return None


def check_target(base_url: str, allow_remote: bool, allow_insecure_http: bool) -> None:
    """Local-only by default; remote needs --allow-remote and https (or --allow-insecure-http)."""
    try:
        parts = urllib.parse.urlsplit(base_url)
        host = (parts.hostname or "").lower()
        _ = parts.port  # raises ValueError on a malformed port
    except ValueError as exc:
        raise ConfigError(f"--base-url 不是合法地址：{exc}")
    if parts.scheme not in ("http", "https") or not host:
        raise ConfigError("--base-url 必须是 http:// 或 https:// 开头的地址")
    if parts.username or parts.password or parts.query or parts.fragment:
        raise ConfigError("--base-url 不能带用户信息、查询串或片段")
    if host in LOCAL_HOSTS:
        return
    if not allow_remote:
        raise ConfigError(f"目标 {host} 不是本机；演示用户的密码是已知的，确认是演示环境后加 --allow-remote")
    if parts.scheme != "https" and not allow_insecure_http:
        raise ConfigError("远程地址必须用 https，否则会明文发送管理员密码和演示密码；确需 http 时再加 --allow-insecure-http")


class Config:
    def __init__(self, values: Dict[str, str], problems: List[str]) -> None:
        self.values = values
        self.problems = problems

    def get(self, key: str) -> Optional[str]:
        return self.values.get(key)


def load_config(environ: Dict[str, str], env_file: Optional[Path], env_file_explicit: bool) -> Config:
    """Process environment first, then the env file; values the parser cannot read are problems."""
    file_values: Dict[str, str] = {}
    problems: List[str] = []
    if env_file is not None:
        if env_file.is_file():
            file_values = parse_env_text(env_file.read_text(encoding="utf-8"))
        elif env_file_explicit:
            problems.append(f"找不到 --env-file 指定的文件：{env_file}")
    values: Dict[str, str] = {}
    for key in ENV_KEYS:
        from_env = environ.get(key)
        if from_env:
            values[key] = from_env
            continue
        from_file = file_values.get(key)
        if not from_file:
            continue
        problem = env_value_problem(from_file)
        if problem:
            problems.append(f".env 中 {key} 的值{problem}，本脚本不解析；该值请改用进程环境变量传入")
            continue
        values[key] = from_file
    return Config(values, problems)


# ====================================================================================================
# HTTP session (ADR-004: cookie session + XSRF-TOKEN cookie → X-XSRF-TOKEN header)
# ====================================================================================================


class ApiError(Exception):
    def __init__(self, status: int, body: Any, method: str, path: str) -> None:
        self.status = status
        self.body = body if isinstance(body, dict) else {}
        self.method = method
        self.path = path
        super().__init__(self.describe())

    @property
    def code(self) -> str:
        return str(self.body.get("code") or (f"HTTP_{self.status}" if self.status else "NETWORK_ERROR"))

    def describe(self) -> str:
        """`code message requestId=...` plus the spec / field error location; never request data."""
        msg = f"{self.code} {self.body.get('message', '')}".rstrip()
        if self.body.get("requestId"):
            msg += f" requestId={self.body['requestId']}"
        details = self.body.get("details")
        if isinstance(details, dict) and ("path" in details or "reason" in details):
            msg += f" (path={details.get('path')!r}, reason={details.get('reason')})"
        field_errors = self.body.get("fieldErrors")
        if isinstance(field_errors, list) and field_errors:
            parts = [f"{e.get('field')}:{e.get('code')}" for e in field_errors[:5] if isinstance(e, dict)]
            msg += " fieldErrors=" + ", ".join(parts)
        return msg


class ShareError(Exception):
    """A resource was created but could not be opened to every user."""


class Session:
    """One logged-in user: its own cookie jar and CSRF token."""

    def __init__(self, base_url: str) -> None:
        self.base_url = base_url.rstrip("/")
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))
        self.user: Dict[str, Any] = {}

    def cookie(self, name: str) -> Optional[str]:
        for c in self.jar:
            if c.name == name:
                return c.value
        return None

    def _send(self, method: str, path: str, body: Any, timeout: float = 0) -> Tuple[int, Any]:
        headers = {"Accept": "application/json"}
        data = None
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        if method != "GET":
            token = self.cookie("XSRF-TOKEN")
            if token is None:
                self.refresh_csrf()
                token = self.cookie("XSRF-TOKEN")
            if token is not None:
                headers["X-XSRF-TOKEN"] = token
        req = urllib.request.Request(self.base_url + path, data=data, method=method, headers=headers)
        try:
            with self.opener.open(req, timeout=timeout or REQUEST_TIMEOUT_SECONDS) as res:
                return res.status, _json(res.read())
        except urllib.error.HTTPError as exc:
            try:
                return exc.code, _json(exc.read())
            finally:
                exc.close()
        except (urllib.error.URLError, OSError) as exc:
            reason = getattr(exc, "reason", exc)
            raise ApiError(0, {"code": "NETWORK_ERROR", "message": str(reason)}, method, path)

    def call(self, method: str, path: str, body: Any = None, ok: Tuple[int, ...] = (200,),
             timeout: float = 0) -> Any:
        status, payload = self._send(method, path, body, timeout)
        if (method != "GET" and status == 403 and isinstance(payload, dict)
                and payload.get("code") == "CSRF_INVALID"):
            self.refresh_csrf()
            status, payload = self._send(method, path, body, timeout)
        if status not in ok:
            raise ApiError(status, payload, method, path)
        return payload

    def get(self, path: str) -> Any:
        return self.call("GET", path)

    def post(self, path: str, body: Any = None, ok: Tuple[int, ...] = (200, 201), timeout: float = 0) -> Any:
        return self.call("POST", path, body, ok, timeout)

    def put(self, path: str, body: Any) -> Any:
        return self.call("PUT", path, body)

    def refresh_csrf(self) -> None:
        status, payload = self._send("GET", "/api/auth/csrf", None)
        if status not in (200, 204):
            raise ApiError(status, payload, "GET", "/api/auth/csrf")

    def login(self, username: str, password: str) -> Dict[str, Any]:
        """Single attempt (never retried: failures count towards the US-04 rate limit)."""
        self.refresh_csrf()
        status, payload = self._send("POST", "/api/auth/login", {"username": username, "password": password})
        if status != 200:
            raise ApiError(status, payload, "POST", "/api/auth/login")
        self.refresh_csrf()  # the token rotates on login
        status, me = self._send("GET", "/api/auth/me", None)
        if status != 200:
            raise ConfigError("登录成功但会话 Cookie 没有生效（BI_COOKIE_SECURE=true 时要用 https 地址），请改用 https 的 --base-url")
        self.user = me if isinstance(me, dict) else {}
        return self.user

    def logout(self) -> None:
        try:
            self._send("POST", "/api/auth/logout", None)
        except ApiError:
            pass


def _json(raw: bytes) -> Any:
    if not raw:
        return None
    try:
        return json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        return None


def q(value: str) -> str:
    return urllib.parse.quote(value, safe="")


# ====================================================================================================
# Engine
# ====================================================================================================

# status → output label (CR-001 §3.5 "输出")
CREATED, DONE, FIXED = "新建", "已做完", "补做"
DEVIATED, DUPLICATE, FAILED, SKIPPED = "偏离清单", "重名", "失败", "跳过：依赖失败"
WILL_CREATE, WILL_FIX, PRECHECK_FAILED = "将新建", "将补做", "预检失败"
WILL_DELETE, DELETED, DELETE_FAILED, NOT_DELETED = "将删除", "已删除", "删除失败", "未删除"
OK_STATUSES = (CREATED, DONE, FIXED, WILL_CREATE, WILL_FIX)
STATUS_ORDER = (CREATED, FIXED, DONE, WILL_CREATE, WILL_FIX, DEVIATED, DUPLICATE, FAILED, SKIPPED,
                PRECHECK_FAILED)

EVERYONE, SOME_USERS = "ALL_USERS", "SPECIFIC_USERS"
VISIBILITY_LABEL = {EVERYONE: "所有登录用户", SOME_USERS: "指定用户", "UNPUBLISHED": "未发布"}

KIND_LABEL = {"user": "用户", "datasource": "数据源", "dataset": "数据集", "chart": "图表", "dashboard": "仪表盘",
              "report": "报表"}


class Record:
    """Outcome of one manifest item."""

    def __init__(self, key: str, kind: str, name: str) -> None:
        self.key = key
        self.kind = kind
        self.name = name
        self.status = ""
        self.id: Optional[int] = None
        self.usable = False  # dependents may build on it (has an ID and the state they need)
        self.pending = False  # dry-run: will exist after a real run, so dependents are "will create" too
        self.taints: List[str] = []  # why its data may not be the demo data; nothing new is built on it then
        self.detail: Dict[str, Any] = {}
        self.notes: List[str] = []


class Seeder:
    def __init__(self, args: argparse.Namespace, config: Config, base_url: str, out: Any) -> None:
        self.args = args
        self.config = config
        self.base_url = base_url
        self.out = out
        self.dry = bool(args.dry_run)
        self.admin = Session(base_url)
        self.editor: Optional[Session] = None
        self.records: Dict[str, Record] = {}
        self.demo_password = config.get("DEMO_USER_PASSWORD") or ""

    # ---------- output ----------

    def emit(self, rec: Record) -> None:
        label = KIND_LABEL[rec.kind]
        suffix = f" (#{rec.id})" if rec.id is not None else ""
        self.out.write(f"[{rec.status}] {label} {rec.name}{suffix}\n")
        for note in rec.notes:
            self.out.write(f"    - {note}\n")
        self.out.flush()

    def finish(self, rec: Record, status: str, *notes: str) -> Record:
        rec.status = status
        rec.notes.extend(n for n in notes if n)
        self.records[rec.key] = rec
        self.emit(rec)
        return rec

    # ---------- lookup ----------

    def all_pages(self, path: str, term: str, match: Callable[[Dict[str, Any]], bool]) -> List[Dict[str, Any]]:
        """Every page of `path?q=term` in `LIST_SORT` order (until page × size >= total), filtered on the client."""
        found: List[Dict[str, Any]] = []
        page = 1
        while True:
            data = self.admin.get(f"{path}?q={q(term)}&sort={q(LIST_SORT)}&size={PAGE_SIZE}&page={page}")
            items = data.get("items") or []
            found.extend(i for i in items if match(i))
            if not items or page * PAGE_SIZE >= int(data.get("total", 0)):
                return found
            page += 1

    def find(self, path: str, name: str, owner_id: Optional[int]) -> List[Dict[str, Any]]:
        """Exact (case-sensitive) name + expected owner; the server's `q` is a contains match."""
        return self.all_pages(path, name, lambda i: i.get("name") == name and i.get("ownerId") == owner_id)

    def find_user(self, username: str) -> List[Dict[str, Any]]:
        """Usernames are unique case-insensitively (US-05)."""
        return self.all_pages("/api/users", username,
                              lambda i: str(i.get("username", "")).lower() == username.lower())

    def owner(self, owner: str) -> Tuple[Optional[Session], Optional[int], Optional[Record]]:
        """Session and user ID for a manifest owner; for EDITOR also the U1 record (dependency)."""
        if owner == ADMIN:
            return self.admin, self.admin.user.get("id"), None
        u1 = self.records.get(EDITOR_USER_KEY)
        return self.editor, (u1.id if u1 else None), u1

    @staticmethod
    def dep_state(*deps: Optional[Record]) -> str:
        """'ok' when every dependency is usable, 'pending' (dry-run) or 'failed'."""
        state = "ok"
        for dep in deps:
            if dep is None:
                continue
            if dep.usable:
                continue
            if dep.pending:
                state = "pending"
                continue
            return "failed"
        return state

    @staticmethod
    def taints(*deps: Optional[Record]) -> List[str]:
        """Every reason of `deps`, once: each record carries the ones of what it is built on."""
        return list(dict.fromkeys(t for dep in deps if dep is not None for t in dep.taints))

    def skip(self, rec: Record, *deps: Optional[Record]) -> None:
        """Skipped because one of `deps` cannot be used, or its data is not the demo data any more (said then)."""
        rec.taints = self.taints(*deps)
        self.finish(rec, SKIPPED, f"{'；'.join(rec.taints)}。不在它上面新建，改回清单的内容后重跑" if rec.taints else "")

    # ---------- users ----------

    def precheck_editor_login(self) -> None:
        """If demo-editor already exists, prove the password before any write (exit 2 otherwise)."""
        spec = next(u for u in USERS if u["key"] == EDITOR_USER_KEY)
        matches = self.find_user(spec["username"])
        if len(matches) != 1 or self.args.reset_demo_passwords:
            return
        user = matches[0]
        if not user.get("enabled") or user.get("role") != spec["role"]:
            return  # reported as deviation later; no login attempt
        session = Session(self.base_url)
        try:
            session.login(spec["username"], self.demo_password)
        except ApiError as exc:
            hint = ""
            if exc.code == "BAD_CREDENTIALS":
                hint = "；已有的 demo-editor 密码与 DEMO_USER_PASSWORD 不一致，可加 --reset-demo-passwords 由管理员重置演示用户密码"
            raise ConfigError(f"以 {spec['username']} 登录失败：{exc.describe()}{hint}")
        self.editor = session

    def seed_users(self) -> None:
        for spec in USERS:
            rec = Record(spec["key"], "user", spec["username"])
            try:
                self.seed_user(spec, rec)
            except ApiError as exc:
                self.finish(rec, FAILED, exc.describe())

    def seed_user(self, spec: Dict[str, Any], rec: Record) -> None:
        matches = self.find_user(spec["username"])
        if len(matches) > 1:
            self.finish(rec, DUPLICATE, f"找到 {len(matches)} 个同名用户")
            return
        if not matches:
            if self.dry:
                rec.pending = True
                self.finish(rec, WILL_CREATE, "" if spec["enabled"] else "新建后禁用")
                return
            user = self.admin.post("/api/users", {"username": spec["username"], "displayName": spec["displayName"],
                                                  "role": spec["role"], "password": self.demo_password})
            rec.id = user["id"]
            rec.detail = user
            if not spec["enabled"]:
                try:
                    self.admin.post(f"/api/users/{rec.id}/disable", None, ok=(200,))
                except ApiError as exc:
                    self.finish(rec, FAILED, f"已新建，禁用失败（重跑会补禁用）：{exc.describe()}")
                    return
            rec.usable = True
            self.finish(rec, CREATED, "" if spec["enabled"] else "已禁用")
            return
        user = matches[0]
        rec.id = user["id"]
        rec.detail = user
        diffs = []
        fixes = []
        if user.get("role") != spec["role"]:
            diffs.append(f"角色为 {user.get('role')}，清单为 {spec['role']}")
        if spec["enabled"] and not user.get("enabled"):
            diffs.append("账号已被禁用，清单为启用")
        if not spec["enabled"] and user.get("enabled"):
            fixes.append("disable")
        if self.args.reset_demo_passwords:
            fixes.append("reset")
        if self.dry:
            notes = (["将补禁用"] if "disable" in fixes else []) + (["将重置密码"] if "reset" in fixes else [])
            rec.usable = not diffs
            status = DEVIATED if diffs else (WILL_FIX if fixes else DONE)
            self.finish(rec, status, *(diffs + notes))
            return
        notes = []
        try:
            if "reset" in fixes:
                self.admin.post(f"/api/users/{rec.id}/reset-password", {"newPassword": self.demo_password}, ok=(200, 204))
                notes.append("已重置密码")
            if "disable" in fixes:
                self.admin.post(f"/api/users/{rec.id}/disable", None, ok=(200,))
                notes.append("已补禁用")
        except ApiError as exc:
            self.finish(rec, FAILED, *(notes + [exc.describe()]))
            return
        rec.usable = not diffs
        status = DEVIATED if diffs else (FIXED if fixes else DONE)
        self.finish(rec, status, *(diffs + notes))

    def login_editor(self) -> None:
        if self.editor is not None or self.dry:
            return
        u1 = self.records.get(EDITOR_USER_KEY)
        if not u1 or not u1.usable:
            return
        session = Session(self.base_url)
        try:
            session.login(EDITOR_USERNAME, self.demo_password)
        except (ApiError, ConfigError) as exc:
            u1.usable = False
            detail = exc.describe() if isinstance(exc, ApiError) else str(exc)
            self.out.write(f"[{FAILED}] 以 {EDITOR_USERNAME} 登录：{detail}；编辑者名下的资源将跳过\n")
            return  # every editor-owned item is then skipped, so the run ends with exit code 1
        self.editor = session

    # ---------- visibility ----------

    @staticmethod
    def share(session: Session, path: str, created: Dict[str, Any]) -> str:
        """Opens the chart or dashboard that this run has just `created` to every user: note for the output.

        Writes nothing when it is open already (server default before #646 and #647). The version of the create response
        is sent, so whoever changed the resource in between gets a 409 VERSION_CONFLICT here instead of an overwrite.
        Only resources of this run are opened, so a rerun reports the one that failed here and leaves it alone."""
        if created.get("visibility") == EVERYONE:
            return ""
        try:
            saved = session.put(f"{path}/{created['id']}/visibility",
                                {"visibility": EVERYONE, "userIds": [], "version": created.get("version")})
            problem = "" if isinstance(saved, dict) and saved.get("visibility") == EVERYONE else "服务端没有返回新的可见范围"
        except ApiError as exc:
            problem = exc.describe()
        if problem:
            raise ShareError(f"已新建，但没能对所有登录用户公开：{problem}；脚本只公开本次新建的，重跑不会补，"
                             "请在页面上把可见范围改成“所有登录用户”，或删除后重跑")
        return "已对所有登录用户公开"

    @staticmethod
    def restricted(existing: Dict[str, Any]) -> List[str]:
        """Deviation of an existing chart or dashboard that is not open to every user. It is never changed here."""
        if existing.get("visibility") == EVERYONE:
            return []
        return ["可见范围不是“所有登录用户”，未改动；要给所有人看，请在页面上改"]

    # ---------- datasources ----------

    def grant_demo_editors(self, ds: Dict[str, Any], deviates: bool = False) -> Tuple[List[str], str]:
        """Grants `ds` to the demo editors that are missing: (their usernames, note for the output).

        `ds` is the datasource that `deviates` was judged on. The grants are saved with its version, not with the current
        one: whoever changed it since then (a sync does not count) gets a 409 VERSION_CONFLICT here, and nobody a grant.
        In --dry-run nothing is written, and users that do not exist yet count as missing. A datasource that deviates
        from the manifest may point to another database, so nobody is granted that one."""
        if ds.get("accessMode") == "ALL_EDITORS":
            return [], "使用范围是“所有编辑者可用”，未改动；要收紧请在数据源详情的“使用授权”里改"
        access = self.admin.get(f"/api/datasources/{ds['id']}/access")
        granted = [g["userId"] for g in access["grants"]]
        missing = {}
        for spec in USERS:
            rec = self.records.get(spec["key"])
            if spec["role"] != "EDITOR" or rec is None or rec.id in granted:
                continue
            # a failed or missing user, or one whose role was changed, is reported as a user; only editors can be added
            if rec.pending or (rec.id is not None and rec.detail.get("role") == "EDITOR"):
                missing[spec["username"]] = rec.id
        if missing and deviates:
            return [], f"没有授权给 {'、'.join(missing)}；数据源与清单不一致，未补授权"
        if missing and not self.dry:
            self.admin.put(f"/api/datasources/{ds['id']}/access",
                           {"accessMode": ds["accessMode"], "userIds": granted + list(missing.values()),
                            "version": ds["version"]})
        return list(missing), ""

    def seed_datasources(self) -> None:
        for spec in DATASOURCES:
            rec = Record(spec["key"], "datasource", spec["name"])
            try:
                self.seed_datasource(spec, rec)
            except ApiError as exc:
                self.finish(rec, FAILED, exc.describe())

    def wait_sync(self, ds_id: int, trigger: bool, fresh: bool) -> Tuple[bool, bool, str]:
        """Returns (succeeded, triggered, last error). `fresh` = just created (auto sync pending)."""
        deadline = time.monotonic() + SYNC_TIMEOUT_SECONDS
        triggered = False
        while True:
            detail = self.admin.get(f"/api/datasources/{ds_id}")
            sync = detail.get("sync") or {}
            status = sync.get("status")
            if status == "SUCCEEDED":
                return True, triggered, ""
            # RUNNING, or the automatic sync of a new datasource has not started yet
            waiting = status == "RUNNING" or (fresh and status == "NEVER" and not triggered)
            if waiting and time.monotonic() < deadline:
                time.sleep(SYNC_POLL_SECONDS)
                continue
            if trigger and not triggered and status != "RUNNING":
                self.admin.post(f"/api/datasources/{ds_id}/sync", None, ok=(200,),
                                timeout=SYNC_REQUEST_TIMEOUT_SECONDS)
                triggered = True
                deadline = time.monotonic() + SYNC_TIMEOUT_SECONDS
                continue
            reason = f"：{sync['errorMessage']}" if sync.get("errorMessage") else ""
            timeout = f"（等待超过 {SYNC_TIMEOUT_SECONDS} 秒）" if waiting else ""
            return False, triggered, f"同步状态 {status}{timeout}{reason}"

    def seed_datasource(self, spec: Dict[str, Any], rec: Record) -> None:
        admin_id = self.admin.user.get("id")
        matches = self.find("/api/datasources", spec["name"], admin_id)
        if len(matches) > 1:
            self.finish(rec, DUPLICATE, f"找到 {len(matches)} 个")
            return
        if not matches:
            if self.dry:
                rec.pending = True
                self.finish(rec, WILL_CREATE, "新建后授权给演示编辑者")
                return
            body = {k: spec[k] for k in ("name", "type", "host", "port", "database", "username", "timezone",
                                         "description")}
            body["password"] = self.config.get(spec["passwordVar"])
            created = self.admin.post("/api/datasources", body, ok=(201,))
            rec.id = created["id"]
            ok, _, err = self.wait_sync(rec.id, trigger=True, fresh=True)
            if not ok:
                self.finish(rec, FAILED, f"已新建，元数据同步未成功（重跑会补触发）：{err}")
                return
            try:
                granted, note = self.grant_demo_editors(created)
            except ApiError as exc:
                self.finish(rec, FAILED, f"已新建，授权失败（重跑会补授权）：{exc.describe()}")
                return
            rec.usable = True
            self.finish(rec, CREATED, "元数据同步成功", f"已授权给 {'、'.join(granted)}" if granted else "", note)
            return
        ds = matches[0]
        rec.id = ds["id"]
        diffs = [f"{k} 为 {ds.get(k)!r}，清单为 {spec[k]!r}"
                 for k in ("type", "host", "port", "database", "username", "timezone") if ds.get(k) != spec[k]]
        if diffs:
            rec.taints = [f"数据源“{spec['name']}”偏离清单"]
        sync_status = (ds.get("sync") or {}).get("status")
        fixes = []
        synced = True
        if sync_status != "SUCCEEDED":
            if self.dry and sync_status != "RUNNING":
                synced = False
                fixes.append(f"同步状态 {sync_status}，将补触发同步")
            else:
                ok, triggered, err = self.wait_sync(rec.id, trigger=not self.dry, fresh=False)
                if not ok:
                    self.finish(rec, FAILED, *diffs, f"元数据同步未成功：{err}")
                    return
                if triggered:
                    fixes.append("已补做元数据同步")
        try:
            granted, note = self.grant_demo_editors(ds, deviates=bool(diffs))
        except ApiError as exc:
            self.finish(rec, FAILED, *diffs, *fixes, f"补授权失败：{exc.describe()}")
            return
        if granted:
            fixes.append(f"{'将补授权给' if self.dry else '已补授权给'} {'、'.join(granted)}")
        rec.usable = synced
        rec.pending = not synced
        status = (WILL_FIX if self.dry else FIXED) if fixes else DONE
        self.finish(rec, DEVIATED if diffs else status, *diffs, *fixes, note)

    # ---------- datasets ----------

    def seed_datasets(self, keys: Tuple[str, ...]) -> None:
        for spec in DATASETS:
            if spec["key"] not in keys:
                continue
            rec = Record(spec["key"], "dataset", spec["name"])
            try:
                self.seed_dataset(spec, rec)
            except ApiError as exc:
                self.finish(rec, FAILED, exc.describe())

    def seed_dataset(self, spec: Dict[str, Any], rec: Record) -> None:
        session, owner_id, owner_rec = self.owner(spec["owner"])
        ds = self.records.get(spec["datasource"])
        state = self.dep_state(owner_rec, ds)
        if state == "failed" or (state == "ok" and session is None and not self.dry):
            self.skip(rec, ds)
            return
        matches = self.find("/api/datasets", spec["name"], owner_id) if owner_id is not None else []
        if len(matches) > 1:
            self.finish(rec, DUPLICATE, f"找到 {len(matches)} 个")
            return
        if not matches:
            if self.taints(ds):
                self.skip(rec, ds)
                return
            if self.dry:
                rec.pending = True
                if spec["kind"] == "SQL" and state == "ok":
                    try:
                        self.admin.post("/api/datasets/sql/dry-run", {"datasourceId": ds.id, "sql": spec["sql"]},
                                        ok=(200,))
                    except ApiError as exc:
                        self.finish(rec, PRECHECK_FAILED, f"SQL 试运行：{exc.describe()}")
                        return
                    self.finish(rec, WILL_CREATE, "SQL 试运行通过")
                    return
                self.finish(rec, WILL_CREATE)
                return
            if spec["kind"] == "TABLE":
                detail = session.post("/api/datasets", {"name": spec["name"], "description": spec["description"],
                                                        "datasourceId": ds.id, "schema": spec["schema"],
                                                        "table": spec["table"]}, ok=(201,))
            else:
                detail = session.post("/api/datasets/sql", {"name": spec["name"], "description": spec["description"],
                                                            "datasourceId": ds.id, "sql": spec["sql"]}, ok=(201,))
            rec.id = detail["id"]
            rec.detail = detail
            rec.usable = True
            if spec.get("fieldEdits"):
                try:
                    rec.detail = self.apply_field_edits(session, detail, spec["fieldEdits"])
                except ApiError as exc:
                    self.finish(rec, FAILED, f"已新建，字段设置失败（重跑会补做）：{exc.describe()}")
                    return
            missing = self.missing_columns(rec.detail, spec.get("columns", []))
            if missing:
                self.finish(rec, DEVIATED, f"缺少列 {', '.join(missing)}")
                return
            self.finish(rec, CREATED, "已设置字段" if spec.get("fieldEdits") else "")
            return
        rec.id = matches[0]["id"]
        detail = self.admin.get(f"/api/datasets/{rec.id}")
        rec.detail = detail
        rec.usable = True
        notes = self.source_diffs(detail, spec, ds)
        status = DEVIATED if notes else DONE
        rec.taints = [f"数据集“{spec['name']}”读的数据偏离清单"] if notes else self.taints(ds)
        # the field settings are made for the columns of the manifest: nothing to complete on another source
        edits = None if notes else spec.get("fieldEdits")
        missing = self.missing_columns(detail, spec.get("columns", []))
        if missing:
            notes.append(f"缺少列 {', '.join(missing)}")
            status = DEVIATED
        if edits:
            diffs = field_edit_diffs(detail, edits)
            if diffs and all_fields_default(detail):
                if self.dry:
                    notes.append("字段仍是默认值，将补做字段设置")
                    status = WILL_FIX if status == DONE else status
                else:
                    session_for_put = session or self.admin
                    try:
                        rec.detail = self.apply_field_edits(session_for_put, detail, edits)
                    except ApiError as exc:
                        self.finish(rec, FAILED, f"补做字段设置失败：{exc.describe()}")
                        return
                    notes.append("已补做字段设置")
                    status = FIXED if status == DONE else status
            elif diffs:
                notes.extend(diffs)
                status = DEVIATED
        self.finish(rec, status, *notes)

    @staticmethod
    def source_diffs(detail: Dict[str, Any], spec: Dict[str, Any], ds: Optional[Record]) -> List[str]:
        """What an existing dataset reads, against the manifest. The SQL itself is not printed: it may be anything."""
        if detail.get("kind") != spec["kind"]:
            return [f"类型为 {detail.get('kind')}，清单为 {spec['kind']}"]
        diffs = []
        if ds is None or detail.get("datasourceId") != ds.id:
            diffs.append(f"用的是另一个数据源“{detail.get('datasourceName')}” (#{detail.get('datasourceId')})")
        if spec["kind"] == "SQL":
            if normalized_sql(detail.get("sql")) != normalized_sql(spec["sql"]):
                diffs.append("SQL 与清单不一致，未改动")
        else:
            source = detail.get("source") or {}
            actual, wanted = (source.get("schema"), source.get("table")), (spec["schema"], spec["table"])
            if actual != wanted:
                diffs.append(f"来源表为 {actual[0]}.{actual[1]}，清单为 {wanted[0]}.{wanted[1]}")
        return diffs

    @staticmethod
    def missing_columns(detail: Dict[str, Any], columns: List[str]) -> List[str]:
        have = {f.get("columnName") for f in detail.get("fields") or []}
        return [c for c in columns if c not in have]

    def apply_field_edits(self, session: Session, detail: Dict[str, Any],
                          edits: Dict[str, Dict[str, Any]]) -> Dict[str, Any]:
        fields = []
        for f in detail.get("fields") or []:
            item = {k: f.get(k) for k in ("id", "displayName", "role", "defaultAggregation", "hidden", "description")}
            item.update(edits.get(f.get("columnName"), {}))
            if item["role"] == "DIMENSION":
                item["defaultAggregation"] = None
            fields.append(item)
        body = {"name": detail["name"], "description": detail.get("description"), "fields": fields,
                "version": detail["version"]}
        return session.put(f"/api/datasets/{detail['id']}", body)

    # ---------- charts ----------

    def seed_charts(self, owner: str) -> None:
        for spec in CHARTS:
            if spec["owner"] != owner:
                continue
            rec = Record(spec["key"], "chart", spec["name"])
            try:
                self.seed_chart(spec, rec)
            except ApiError as exc:
                self.finish(rec, FAILED, exc.describe())
            except ShareError as exc:
                self.finish(rec, FAILED, str(exc))

    def seed_chart(self, spec: Dict[str, Any], rec: Record) -> None:
        session, owner_id, owner_rec = self.owner(spec["owner"])
        dataset = self.records.get(spec["dataset"])
        state = self.dep_state(owner_rec, dataset)
        if state == "failed" or (state == "ok" and session is None and not self.dry):
            self.skip(rec, dataset)
            return
        missing: List[str] = []
        body_spec: Optional[Dict[str, Any]] = None
        if dataset is not None and dataset.usable:
            fields = {f["columnName"]: f["id"] for f in dataset.detail.get("fields") or []}
            missing = sorted({c for c in spec_columns(spec["spec"]) if c not in fields})
            if not missing:
                body_spec = build_spec(spec, dataset.id, fields)
        matches = self.find("/api/charts", spec["name"], owner_id) if owner_id is not None else []
        if len(matches) > 1:
            self.finish(rec, DUPLICATE, f"找到 {len(matches)} 个")
            return
        if matches:
            rec.id = matches[0]["id"]
            rec.usable = True
            # its specification is not compared, but a new dashboard must not show other data either
            same = dataset is not None and matches[0].get("datasetId") == dataset.id
            rec.taints = self.taints(dataset) if same else [f"图表“{spec['name']}”用的不是清单里的数据集"]
            diffs = self.restricted(matches[0])
            if matches[0].get("chartType") != spec["type"]:
                diffs.insert(0, f"类型为 {matches[0].get('chartType')}，清单为 {spec['type']}")
            self.finish(rec, DEVIATED if diffs else DONE, *diffs)
            return
        if self.taints(dataset):
            self.skip(rec, dataset)
            return
        if missing:
            self.finish(rec, SKIPPED, f"数据集缺少列 {', '.join(missing)}")
            return
        if self.dry:
            rec.pending = True
            if body_spec is None:
                self.finish(rec, WILL_CREATE)
                return
            try:
                self.admin.post("/api/charts/preview", {"spec": body_spec}, ok=(200,))
            except ApiError as exc:
                self.finish(rec, PRECHECK_FAILED, f"规格预检：{exc.describe()}")
                return
            self.finish(rec, WILL_CREATE, "规格预检通过")
            return
        chart = session.post("/api/charts", {"name": spec["name"], "description": spec["description"],
                                             "spec": body_spec}, ok=(201,))
        rec.id = chart["id"]
        note = self.share(session, "/api/charts", chart)
        rec.usable = True
        self.finish(rec, CREATED, note)

    # ---------- dashboards ----------

    def seed_dashboards(self, keys: Tuple[str, ...]) -> None:
        for spec in DASHBOARDS:
            if spec["key"] not in keys:
                continue
            rec = Record(spec["key"], "dashboard", spec["name"])
            try:
                self.seed_dashboard(spec, rec)
            except ApiError as exc:
                self.finish(rec, FAILED, exc.describe())
            except ShareError as exc:
                self.finish(rec, FAILED, str(exc))

    def seed_dashboard(self, spec: Dict[str, Any], rec: Record) -> None:
        session, owner_id, owner_rec = self.owner(spec["owner"])
        chart_recs = [self.records.get(item["chart"]) for item in spec["layout"]]
        dataset_recs = [self.records.get(f["dataset"]) for f in spec["filters"]]
        matches = self.find("/api/dashboards", spec["name"], owner_id) if owner_id is not None else []
        if len(matches) > 1:
            self.finish(rec, DUPLICATE, f"找到 {len(matches)} 个")
            return
        if matches:
            rec.id = matches[0]["id"]
            rec.usable = True
            detail = self.admin.get(f"/api/dashboards/{rec.id}")
            have_charts = {item.get("chartId") for item in detail.get("layout") or []}
            have_filters = {f.get("id") for f in detail.get("filters") or []}
            diffs = []
            for item, crec in zip(spec["layout"], chart_recs):
                if crec is None or crec.id is None or crec.id not in have_charts:
                    diffs.append(f"布局中缺少图表 {item['chart']}")
            for f in spec["filters"]:
                if f["id"] not in have_filters:
                    diffs.append(f"缺少筛选器 {f['id']}")
            diffs.extend(self.restricted(detail))
            self.finish(rec, DEVIATED if diffs else DONE, *diffs)
            return
        state = self.dep_state(owner_rec, *chart_recs, *dataset_recs)
        if (state == "failed" or self.taints(*chart_recs, *dataset_recs)
                or (state == "ok" and session is None and not self.dry)):
            self.skip(rec, *chart_recs, *dataset_recs)
            return
        if self.dry:
            rec.pending = True
            self.finish(rec, WILL_CREATE)
            return
        body = build_dashboard(spec, self.records)
        if body is None:
            self.finish(rec, SKIPPED, "筛选器绑定的列在数据集中不存在")
            return
        dashboard = session.post("/api/dashboards", body, ok=(201,))
        rec.id = dashboard["id"]
        note = self.share(session, "/api/dashboards", dashboard)
        rec.usable = True
        self.finish(rec, CREATED, note)

    # ---------- reports ----------

    def seed_reports(self) -> None:
        for spec in REPORTS:
            rec = Record(spec["key"], "report", spec["name"])
            try:
                self.seed_report(spec, rec)
            except ApiError as exc:
                self.finish(rec, FAILED, exc.describe())
            except ShareError as exc:
                self.finish(rec, FAILED, str(exc))

    def seed_report(self, spec: Dict[str, Any], rec: Record) -> None:
        session, owner_id, owner_rec = self.owner(spec["owner"])
        # one entry for each key, also for one that is not found: no entry at all means "everybody"
        names = {u["key"]: u["username"] for u in USERS}
        readers = {names.get(key, key): self.records.get(key) for key in spec["visibleTo"]}
        matches = self.find("/api/reports", spec["name"], owner_id) if owner_id is not None else []
        if len(matches) > 1:
            self.finish(rec, DUPLICATE, f"找到 {len(matches)} 个")
            return
        if matches:
            rec.id = matches[0]["id"]
            rec.usable = True
            diffs = self.report_visibility_diffs(matches[0], readers)
            self.finish(rec, DEVIATED if diffs else DONE, *diffs)
            return
        datasets = {key: self.records.get(key) for key in report_datasets(spec["template"])}
        state = self.dep_state(owner_rec, *datasets.values(), *readers.values())
        if (state == "failed" or self.taints(*datasets.values())
                or (state == "ok" and session is None and not self.dry)):
            self.skip(rec, *datasets.values())
            return
        unknown = [name for name, user in readers.items() if user is None or (user.id is None and not user.pending)]
        if unknown:
            self.finish(rec, PRECHECK_FAILED if self.dry else FAILED, f"找不到要指定的用户 {'、'.join(unknown)}，没有新建")
            return
        if state == "pending":
            rec.pending = True
            self.finish(rec, WILL_CREATE)
            return
        template, missing = build_template(spec["template"], datasets)
        if missing:
            self.finish(rec, SKIPPED, f"数据集缺少列 {', '.join(missing)}")
            return
        if self.dry:
            rec.pending = True
            try:
                self.admin.post("/api/reports/preview", {"template": template}, ok=(200,))
            except ApiError as exc:
                self.finish(rec, PRECHECK_FAILED, f"模板预检：{exc.describe()}")
                return
            self.finish(rec, WILL_CREATE, "模板预检通过")
            return
        report = session.post("/api/reports", {"name": spec["name"], "description": spec["description"],
                                               "template": template}, ok=(201,))
        rec.id = report["id"]
        note = self.publish(session, report, {name: user.id if user else None for name, user in readers.items()})
        rec.usable = True
        self.finish(rec, CREATED, note)

    @staticmethod
    def publish(session: Session, created: Dict[str, Any], readers: Dict[str, Optional[int]]) -> str:
        """Publishes the report that this run has just `created`, in one write: note for the output.

        To `readers` (username → ID) only, or to every user when there are none. Nothing is sent when one of them has no
        ID: fewer readers must never end up as "everybody". Sends the version of the create response, for the same
        reason as `share`."""
        target = SOME_USERS if readers else EVERYONE
        audience = f"指定用户（{'、'.join(readers)}）" if readers else "所有登录用户"
        wanted = sorted(i for i in readers.values() if i is not None)
        problem = "" if len(wanted) == len(readers) else "有指定的用户找不到"
        if not problem:
            try:
                saved = session.put(f"/api/reports/{created['id']}/visibility",
                                    {"visibility": target, "userIds": wanted, "version": created.get("version")})
                saved = saved if isinstance(saved, dict) else {}
                ok = (saved.get("visibility") == target
                      and sorted(u.get("userId") for u in saved.get("users") or []) == wanted)
                problem = "" if ok else "服务端返回的可见范围和要求的不一致"
            except ApiError as exc:
                problem = exc.describe()
        if problem:
            raise ShareError(f"已新建，但没能发布给{audience}：{problem}；脚本只发布本次新建的，重跑不会补，"
                             "请在页面上设置可见范围，或删除后重跑")
        return f"已发布给{audience}"

    def report_visibility_diffs(self, existing: Dict[str, Any], readers: Dict[str, Optional[Record]]) -> List[str]:
        """Deviations of an existing report from the manifest. Nothing is changed here; other readers are fine."""
        target = SOME_USERS if readers else EVERYONE
        actual = str(existing.get("visibility"))
        if actual != target:
            return [f"可见范围是“{VISIBILITY_LABEL.get(actual, actual)}”，清单为“{VISIBILITY_LABEL[target]}”，未改动；要改请在页面上改"]
        if not readers:
            return []
        listed = {u.get("userId") for u in self.admin.get(f"/api/reports/{existing['id']}/visibility").get("users") or []}
        missing = [name for name, user in readers.items() if user is None or user.id not in listed]
        return [f"可见名单里没有 {'、'.join(missing)}，未改动；要加请在页面上改"] if missing else []

    # ---------- run ----------

    def run(self) -> int:
        self.seed_users()
        self.login_editor()
        self.seed_datasources()
        self.seed_datasets(("D1", "D2", "D4", "D5"))
        self.seed_datasets(("D3",))
        self.seed_charts(EDITOR)
        self.seed_charts(ADMIN)
        self.seed_dashboards(("DB1", "DB3", "DB2"))
        self.seed_reports()
        return self.summary()

    def summary(self) -> int:
        counts: Dict[str, int] = {}
        for rec in self.records.values():
            counts[rec.status] = counts.get(rec.status, 0) + 1
        parts = [f"{s} {counts[s]}" for s in STATUS_ORDER if counts.get(s)]
        title = "汇总（--dry-run，未写入）" if self.dry else "汇总"
        self.out.write(f"\n{title}：共 {len(self.records)} 项；" + "，".join(parts) + "\n")
        names = "、".join(u["username"] + ("" if u["enabled"] else "（已禁用）") for u in USERS)
        self.out.write(f"演示账号：{names}；密码为 DEMO_USER_PASSWORD 的值\n")
        bad = any(r.status not in OK_STATUSES for r in self.records.values())
        return 1 if bad else 0

    # ---------- purge (CR-001 §3.5 "--purge") ----------

    def purge_plan(self) -> Tuple[List[PurgeItem], List[PurgeItem]]:
        """(manifest resources to delete in deletion order, prefixed resources that stay).

        Every prefixed resource is listed (all pages, `startswith` on the client); a resource is a
        manifest resource only when its type, exact name and owner are those of a manifest item
        (users: U1～U4 by username, case-insensitively, never the admin running the script).
        """
        admin_id = self.admin.user.get("id")
        admin_name = str(self.admin.user.get("username") or "")
        targets: List[PurgeItem] = []
        keep: List[PurgeItem] = []

        manifest_users = {u["username"].lower() for u in USERS}
        users = self.all_pages("/api/users", USER_PREFIX,
                               lambda i: str(i.get("username", "")).lower().startswith(USER_PREFIX))
        editor_id: Optional[int] = None
        user_items: List[PurgeItem] = []
        for u in users:
            item = PurgeItem("user", u["id"], str(u.get("username")), "")
            username = item.name.lower()
            if u["id"] == admin_id:
                item.reason = "是运行本脚本的管理员（U0），从不删除"
                keep.append(item)
            elif username in manifest_users:
                if username == EDITOR_USERNAME:
                    editor_id = u["id"]
                user_items.append(item)
            else:
                item.reason = "用户名不在清单中"
                keep.append(item)

        owners = {ADMIN: (admin_id, admin_name), EDITOR: (editor_id, EDITOR_USERNAME)}
        for kind, path, manifest in PURGE_KINDS:
            expected = {spec["name"]: owners[spec.get("owner", ADMIN)] for spec in manifest}
            found = self.all_pages(path, PREFIX, lambda i: str(i.get("name", "")).startswith(PREFIX))
            for res in found:
                name = str(res.get("name"))
                item = PurgeItem(kind, res["id"], name, str(res.get("ownerName") or res.get("ownerId")))
                if name not in expected:
                    item.reason = f"名称不在清单中，所有者 {item.owner}"
                    keep.append(item)
                    continue
                owner_id, owner_name = expected[name]
                if owner_id is None or res.get("ownerId") != owner_id:
                    item.reason = f"所有者为 {item.owner}，清单为 {owner_name}"
                    keep.append(item)
                    continue
                targets.append(item)
        return targets + user_items, keep

    def purge(self, execute: bool) -> int:
        try:
            targets, keep = self.purge_plan()
        except ApiError as exc:
            self.out.write(f"[{FAILED}] 列举演示资源：{exc.describe()}；未删除任何资源\n")
            return 1
        failed = 0
        if execute:
            self.out.write("删除清单内的资源（类型 + 名称 + 所有者都对上）：\n")
        else:
            self.out.write("将删除（清单内，类型 + 名称 + 所有者都对上）：\n")
        for item in targets:
            if execute:
                self.delete(item)
                failed += item.status == DELETE_FAILED
            else:
                item.status = WILL_DELETE
            self.emit_purge(item)
        if not targets:
            self.out.write("    （无）\n")
        self.out.write("\n疑似演示资源，未删除（带前缀但不在清单里，或所有者不符；请人工处理）：\n")
        for item in keep:
            item.status = NOT_DELETED
            item.notes.append(item.reason)
            self.emit_purge(item)
        if not keep:
            self.out.write("    （无）\n")
        if execute:
            parts = [f"{DELETED} {len(targets) - failed}", f"{DELETE_FAILED} {failed}"]
            title = "汇总（--purge --yes）"
        else:
            parts = [f"{WILL_DELETE} {len(targets)}"]
            why = "--dry-run" if self.dry else "没有 --yes"
            title = f"汇总（--purge，{why}，只列出，没有删除）"
        parts.append(f"{NOT_DELETED} {len(keep)}")
        self.out.write(f"\n{title}：" + "，".join(parts) + "\n")
        if not execute and targets and not self.dry:
            self.out.write("确认上面的清单后，加 --yes 执行删除\n")
        return 1 if failed else 0

    def delete(self, item: PurgeItem) -> None:
        path = DELETE_PATHS.get(item.kind)
        if path is None:
            # a bug in this script, not a server answer: never guess a path (a 404 would read as "deleted")
            raise ValueError(f"no DELETE path for resource kind {item.kind!r}")
        try:
            self.admin.call("DELETE", f"{path}/{item.id}", ok=(200, 204))
        except ApiError as exc:
            if exc.status == 404:
                item.status = DELETED
                item.notes.append("删除时已不存在")
                return
            item.status = DELETE_FAILED
            item.notes.append(exc.describe())
            item.notes.extend(reference_notes(exc))
            return
        item.status = DELETED

    def emit_purge(self, item: PurgeItem) -> None:
        self.out.write(f"[{item.status}] {KIND_LABEL[item.kind]} {item.name} (#{item.id})\n")
        for note in item.notes:
            self.out.write(f"    - {note}\n")
        self.out.flush()


class PurgeItem:
    """One resource seen by `--purge`."""

    def __init__(self, kind: str, rid: int, name: str, owner: str) -> None:
        self.kind = kind
        self.id = rid
        self.name = name
        self.owner = owner
        self.reason = ""
        self.status = ""
        self.notes: List[str] = []


# deletion order (CR-001 §3.5): reports → dashboards → charts → datasets → datasources, then users
PURGE_KINDS: Tuple[Tuple[str, str, List[Dict[str, Any]]], ...] = (
    ("report", "/api/reports", REPORTS),
    ("dashboard", "/api/dashboards", DASHBOARDS),
    ("chart", "/api/charts", CHARTS),
    ("dataset", "/api/datasets", DATASETS),
    ("datasource", "/api/datasources", DATASOURCES),
)
# DELETE /<path>/{id} per resource kind (#235): explicit, no default
DELETE_PATHS: Dict[str, str] = {
    "report": "/api/reports",
    "dashboard": "/api/dashboards",
    "chart": "/api/charts",
    "dataset": "/api/datasets",
    "datasource": "/api/datasources",
    "user": "/api/users",
}
REF_LABEL = {"DATASOURCE": "数据源", "DATASET": "数据集", "CHART": "图表", "DASHBOARD": "仪表盘", "REPORT": "报表",
             "USER": "用户"}


def reference_notes(exc: ApiError) -> List[str]:
    """Referrers of a 409 RESOURCE_IN_USE (openapi ResourceInUseDetails, at most 50 listed)."""
    if exc.status != 409:
        return []
    details = exc.body.get("details")
    details = details if isinstance(details, dict) else {}
    refs = details.get("references")
    if not isinstance(refs, list):
        return ["引用方未知（后端由外键兜底，没有返回列表）；请在界面上查看后手工处理"]
    notes = []
    for ref in refs:
        if not isinstance(ref, dict):
            continue
        label = REF_LABEL.get(str(ref.get("type")), str(ref.get("type")))
        notes.append(f"引用方：{label} {ref.get('name')} (#{ref.get('id')})，所有者 {ref.get('ownerName')}")
    total = details.get("total")
    if isinstance(total, int) and total > len(notes):
        notes.append(f"引用方共 {total} 个，以上只列出 {len(notes)} 个")
    return notes


def normalized_sql(sql: Any) -> Optional[str]:
    """SQL text as the server stores it (SqlGuard: trimmed, without one trailing semicolon), line ends aside.

    Nothing else is evened out, as it could be part of a string literal. None when there is none."""
    if not isinstance(sql, str):
        return None
    text = sql.replace("\r\n", "\n").strip()
    return text[:-1].rstrip() if text.endswith(";") else text


def spec_columns(value: Any) -> List[str]:
    """Column names referenced by a manifest spec (every Col placeholder)."""
    if isinstance(value, Col):
        return [value.name]
    if isinstance(value, dict):
        return [c for v in value.values() for c in spec_columns(v)]
    if isinstance(value, list):
        return [c for v in value for c in spec_columns(v)]
    return []


def resolve(value: Any, fields: Dict[str, int]) -> Any:
    if isinstance(value, Col):
        return fields[value.name]
    if isinstance(value, dict):
        return {k: resolve(v, fields) for k, v in value.items()}
    if isinstance(value, list):
        return [resolve(v, fields) for v in value]
    return value


def build_spec(chart: Dict[str, Any], dataset_id: int, fields: Dict[str, int]) -> Dict[str, Any]:
    spec = {"specVersion": 1, "chartType": chart["type"], "datasetId": dataset_id}
    spec.update(resolve(chart["spec"], fields))
    return spec


def _walk(value: Any) -> List[Any]:
    """Every placeholder (Col, Ds) in a report template."""
    if isinstance(value, (Col, Ds)):
        return [value]
    children = value.values() if isinstance(value, dict) else value if isinstance(value, list) else ()
    return [p for child in children for p in _walk(child)]


def report_datasets(template: Dict[str, Any]) -> List[str]:
    """Manifest keys of the datasets that a report template reads."""
    return sorted({p.key for p in _walk(template) if isinstance(p, Ds)})


def build_template(template: Dict[str, Any], datasets: Dict[str, Optional[Record]]) -> Tuple[Dict[str, Any], List[str]]:
    """(template with the IDs of the datasets and fields, missing columns; the template is useless if there are any)."""
    fields = {key: {f["columnName"]: f["id"] for f in rec.detail.get("fields") or []}
              for key, rec in datasets.items() if rec is not None}
    missing = {f"{p.dataset}.{p.name}" for p in _walk(template)
               if isinstance(p, Col) and p.name not in fields.get(p.dataset, {})}

    def fill(value: Any) -> Any:
        if isinstance(value, Col):
            return fields.get(value.dataset, {}).get(value.name)
        if isinstance(value, Ds):
            rec = datasets[value.key]
            return rec.id if rec is not None else None
        if isinstance(value, dict):
            return {k: fill(v) for k, v in value.items()}
        return [fill(v) for v in value] if isinstance(value, list) else value

    return fill(template), sorted(missing)


def build_dashboard(spec: Dict[str, Any], records: Dict[str, Record]) -> Optional[Dict[str, Any]]:
    layout = [{"chartId": records[i["chart"]].id, "x": i["x"], "y": i["y"], "w": i["w"], "h": i["h"]}
              for i in spec["layout"]]
    filters = []
    for f in spec["filters"]:
        dataset = records[f["dataset"]]
        fields = {fd["columnName"]: fd["id"] for fd in dataset.detail.get("fields") or []}
        if f["column"] not in fields:
            return None
        filters.append({"id": f["id"], "name": f["name"], "type": f["type"], "datasetId": dataset.id,
                        "fieldId": fields[f["column"]], "multiple": f["multiple"],
                        "excludedChartIds": [records[c].id for c in f["excluded"]],
                        "defaultValues": f["defaultValues"]})
    return {"name": spec["name"], "description": spec["description"], "layout": layout, "filters": filters}


def default_field(field: Dict[str, Any]) -> Dict[str, Any]:
    """US-30 defaults for a generated field."""
    numeric = field.get("dataType") in ("INTEGER", "DECIMAL")
    return {"displayName": field.get("columnName"), "role": "MEASURE" if numeric else "DIMENSION",
            "defaultAggregation": "SUM" if numeric else None, "hidden": field.get("dataType") == "UNKNOWN",
            "description": None}


def all_fields_default(detail: Dict[str, Any]) -> bool:
    for f in detail.get("fields") or []:
        expected = default_field(f)
        actual = {k: f.get(k) for k in expected}
        if actual["description"] == "":
            actual["description"] = None
        if actual != expected:
            return False
    return True


def field_edit_diffs(detail: Dict[str, Any], edits: Dict[str, Dict[str, Any]]) -> List[str]:
    by_column = {f.get("columnName"): f for f in detail.get("fields") or []}
    diffs = []
    for column, wanted in edits.items():
        field = by_column.get(column)
        if field is None:
            diffs.append(f"缺少字段 {column}")
            continue
        for key, value in wanted.items():
            if field.get(key) != value:
                diffs.append(f"字段 {column} 的 {key} 为 {field.get(key)!r}，清单为 {value!r}")
    return diffs


# ====================================================================================================
# CLI
# ====================================================================================================


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        description="经 REST API 建 CR-001 的演示数据（用户、数据源、数据集、图表、仪表盘、报表），或用 --purge 清理。密码只从环境变量或 .env 读取。")
    p.add_argument("--base-url", help="BI 地址，默认 http://localhost:${BI_HTTP_PORT:-8080}")
    p.add_argument("--env-file", help="配置文件，默认仓库根目录的 .env；进程环境变量优先")
    p.add_argument("--dry-run", action="store_true", help="只查看和预检，不写元数据库")
    p.add_argument("--purge", action="store_true",
                   help="清理演示数据：只列出清单内的资源和带前缀但不在清单里的资源；加 --yes 才删除")
    p.add_argument("--yes", action="store_true", help="配合 --purge，确认删除清单内的资源")
    p.add_argument("--reset-demo-passwords", action="store_true",
                   help="由管理员把已有演示用户的密码重置为 DEMO_USER_PASSWORD")
    p.add_argument("--allow-remote", action="store_true", help="允许非本机地址（必须 https）")
    p.add_argument("--allow-insecure-http", action="store_true", help="配合 --allow-remote，允许远程用 http")
    return p


def prompt_password(prompt: str) -> str:
    return getpass.getpass(prompt)


def main(argv: Optional[List[str]] = None, environ: Optional[Dict[str, str]] = None,
         out: Any = None, err: Any = None, stdin_isatty: Optional[Callable[[], bool]] = None) -> int:
    out = out or sys.stdout
    err = err or sys.stderr
    environ = dict(os.environ) if environ is None else environ
    isatty = stdin_isatty or (lambda: sys.stdin is not None and sys.stdin.isatty())
    args = build_parser().parse_args(argv)
    try:
        env_file = Path(args.env_file) if args.env_file else DEFAULT_ENV_FILE
        config = load_config(environ, env_file, bool(args.env_file))
        problems = list(config.problems)
        if args.yes and not args.purge:
            problems.append("--yes 只能和 --purge 一起用")
        if args.purge and args.reset_demo_passwords:
            problems.append("--purge 不能和 --reset-demo-passwords 一起用")
        # --purge only logs in as the admin: the data source and demo passwords are not needed
        required = ("BI_ADMIN_USERNAME",) if args.purge else (
            "BI_ADMIN_USERNAME", "SAMPLE_PG_READER_PASSWORD", "SAMPLE_MYSQL_READER_PASSWORD", "DEMO_USER_PASSWORD")
        for key in required:
            if not config.get(key) and not any(key in p for p in problems):
                problems.append(f"缺少 {key}（设在进程环境变量或 .env 中）")
        demo_pw = config.get("DEMO_USER_PASSWORD")
        if demo_pw and not args.purge:
            problem = demo_password_problem(demo_pw)
            if problem:
                problems.append(f"DEMO_USER_PASSWORD 不合规：{problem}")
        base_url = args.base_url
        if not base_url:
            port = config.get("BI_HTTP_PORT") or "8080"
            if not re.match(r"^[0-9]{1,5}$", port):
                problems.append("BI_HTTP_PORT 不是端口号")
            base_url = f"http://localhost:{port}"
        base_url = base_url.rstrip("/")
        try:
            check_target(base_url, args.allow_remote, args.allow_insecure_http)
        except ConfigError as exc:
            problems.append(str(exc))
        admin_pw_missing = not config.get("BI_ADMIN_PASSWORD")
        if admin_pw_missing and not isatty():
            problems.append("缺少 BI_ADMIN_PASSWORD（设在进程环境变量或 .env 中，或在终端下运行以交互输入）")
        if problems:
            for p in problems:
                err.write(f"配置错误：{p}\n")
            return 2

        seeder = Seeder(args, config, base_url, out)
        execute_purge = args.purge and args.yes and not seeder.dry
        mode = ""
        if args.purge:
            mode = "（--purge --yes，删除清单内的资源）" if execute_purge else "（--purge，只列出，不删除）"
        elif seeder.dry:
            mode = "（--dry-run，不写入）"
        out.write(f"目标 {base_url}{mode}\n")
        out.flush()
        try:
            health = seeder.admin.get("/api/health")
        except ApiError as exc:
            raise ConfigError(f"{base_url}/api/health 不通：{exc.describe()}")
        if not isinstance(health, dict) or health.get("status") != "UP":
            raise ConfigError(f"{base_url}/api/health 不是 UP")
        if admin_pw_missing:
            config.values["BI_ADMIN_PASSWORD"] = prompt_password(f"{config.get('BI_ADMIN_USERNAME')} 的密码：")
        try:
            me = seeder.admin.login(config.get("BI_ADMIN_USERNAME") or "", config.get("BI_ADMIN_PASSWORD") or "")
        except ApiError as exc:
            raise ConfigError(
                f"管理员登录失败（不重试，避免触发登录限流）：{exc.describe()}。"
                "BI_ADMIN_PASSWORD 只在首次启动时生效；界面上改过密码时，用进程环境变量覆盖"
                "（BI_ADMIN_PASSWORD=... python3 scripts/seed_demo.py），或从 .env 删掉该行后在终端下交互输入")
        try:
            if me.get("role") != "ADMIN":
                raise ConfigError(f"{config.get('BI_ADMIN_USERNAME')} 不是管理员")
            if args.purge:
                return seeder.purge(execute_purge)
            try:
                seeder.precheck_editor_login()
            except ApiError as exc:
                raise ConfigError(f"查询用户失败：{exc.describe()}")
            return seeder.run()
        except ApiError as exc:  # safety net: every seed_* step already records its own API errors
            err.write(f"[{FAILED}] {exc.method} {exc.path}：{exc.describe()}\n")
            return 1
        finally:
            if seeder.editor is not None:
                seeder.editor.logout()
            seeder.admin.logout()
    except ConfigError as exc:
        err.write(f"前置检查失败：{exc}\n")
        return 2


if __name__ == "__main__":
    sys.exit(main())
