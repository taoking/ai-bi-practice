"""Unit tests for seed_demo.py (CR-001 §4.4): manifest checks, .env parsing, pre-flight checks and the
engine against an in-process fake BI API (http.server in a thread)."""
from __future__ import annotations

import ast
import http.cookies
import io
import json
import re
import secrets
import shutil
import subprocess
import tempfile
import sys
import threading
import tokenize
import types
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple
from urllib.parse import parse_qs, urlsplit

import seed_demo as sd

ROOT = Path(__file__).resolve().parent.parent
EXPECTED = json.loads((ROOT / "sample-data" / "expected" / "expected.json").read_text(encoding="utf-8"))

ADMIN_PW = "Fake-Admin-Passw0rd"
DEMO_PW = "Fake-Demo-Passw0rd"
PG_PW = "fake-pg-reader-secret"
MYSQL_PW = "fake-mysql-reader-secret"
SECRETS = (ADMIN_PW, DEMO_PW, PG_PW, MYSQL_PW)
DRY_RUN_WHITELIST = {"/api/auth/login", "/api/auth/logout", "/api/charts/preview", "/api/datasets/sql/dry-run",
                     "/api/reports/preview"}
SAMPLES = ROOT / "docs" / "03-设计" / "report-samples"


def table_columns(table: str) -> List[Tuple[str, str]]:
    return [(c["name"], c["systemType"]) for c in EXPECTED["tables"][table]["columns"]]


SQL_COLUMNS = {
    "D4": [("order_date", "DATE"), ("region", "STRING"), ("manager", "STRING"), ("category", "STRING"),
           ("amount", "DECIMAL"), ("order_size", "STRING")],
    "D5": [("ym", "STRING"), ("channel", "STRING"), ("orders", "INTEGER"), ("amount", "DECIMAL")],
}


# list endpoint -> allowed `sort` fields (openapi.yaml `x-sort-fields`)
SORT_FIELDS = {
    "users": {"username", "displayName", "role", "createdAt", "updatedAt"},
    "datasources": {"name", "type", "createdAt", "updatedAt"},
    "datasets": {"name", "createdAt", "updatedAt"},
    "charts": {"name", "chartType", "createdAt", "updatedAt"},
    "dashboards": {"name", "createdAt", "updatedAt"},
    "reports": {"name", "createdAt", "updatedAt"},
}


def dataset_columns(spec: Dict[str, Any]) -> List[str]:
    if spec["kind"] == "TABLE":
        return [c for c, _ in table_columns(spec["table"])]
    return list(spec["columns"])


def used_datasets(value: Any) -> List[int]:
    """Every `datasetId` in a report template: sources and choices of parameters."""
    if isinstance(value, dict):
        own = [value["datasetId"]] if "datasetId" in value else []
        return own + [i for v in value.values() for i in used_datasets(v)]
    return [i for v in value for i in used_datasets(v)] if isinstance(value, list) else []


# ====================================================================================================
# Fake BI API
# ====================================================================================================


class FakeBI:
    """Just enough of openapi.yaml for the seeder: sessions, CSRF, users, datasources, datasets, charts,
    dashboards, reports; every request is logged as (method, path)."""

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.log: List[Tuple[str, str]] = []
        self.next_id = 100
        self.users: List[Dict[str, Any]] = [self._user("admin", "管理员", "ADMIN", ADMIN_PW)]
        self.sessions: Dict[str, int] = {}
        self.datasources: List[Dict[str, Any]] = []
        self.grants: Dict[int, List[int]] = {}  # datasource ID -> user IDs
        # called with the datasource before its grants are read or a sync is started, like somebody else's request
        self.interfere: Callable[[str, Dict[str, Any]], None] = lambda action, ds: None
        self.datasets: List[Dict[str, Any]] = []
        self.charts: List[Dict[str, Any]] = []
        self.dashboards: List[Dict[str, Any]] = []
        self.reports: List[Dict[str, Any]] = []
        self.readers: Dict[int, List[int]] = {}  # report ID -> user IDs
        self.faults: Dict[str, int] = {}  # "METHOD /regex" -> how many times to answer 500
        self.csrf_reject_once: set = set()  # "METHOD path" -> answer CSRF_INVALID once
        # visibility of a new chart / dashboard: ALL_USERS until #646 / #647, SPECIFIC_USERS (nobody) after them
        self.new_visibility = {"charts": "ALL_USERS", "dashboards": "ALL_USERS"}
        self.visibility_ignored = False  # PUT .../visibility answers 200 but changes nothing
        self.report_version = 0  # version of a new report
        # called with a new report after the response for it was made, like somebody else's request
        self.after_report: Callable[[Dict[str, Any]], None] = lambda report: None
        self.saved_readers: Callable[[List[int]], List[int]] = lambda ids: ids  # the list that ends up being stored
        self.visibility_puts: List[Tuple[str, Dict[str, Any], int]] = []  # (path, body, user ID)
        self.sync_result = "SUCCEEDED"
        self.reject_login: set = set()  # usernames answered with 401 BAD_CREDENTIALS
        self.no_session_cookie = False  # login 200 without a usable session (BI_COOKIE_SECURE over http)
        self.sync_sequence: List[str] = []  # sync statuses served by successive datasource detail GETs
        self.fk_fallback = False  # 409 RESOURCE_IN_USE without `references` (foreign-key fallback, US-72)
        self.list_queries: List[Tuple[str, Dict[str, List[str]]]] = []  # (path, query) of every list GET
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), self._handler())
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    @property
    def base_url(self) -> str:
        return f"http://127.0.0.1:{self.server.server_address[1]}"

    def close(self) -> None:
        self.server.shutdown()
        self.server.server_close()

    def new_id(self) -> int:
        self.next_id += 1
        return self.next_id

    def _user(self, username: str, display: str, role: str, password: str) -> Dict[str, Any]:
        self.next_id = getattr(self, "next_id", 100) + 1
        return {"id": self.next_id, "username": username, "displayName": display, "role": role, "enabled": True,
                "version": 0, "password": password}

    def writes(self) -> List[Tuple[str, str]]:
        return [(m, p) for m, p in self.log if m != "GET"]

    def user_by_name(self, username: str) -> Dict[str, Any]:
        return next(u for u in self.users if u["username"] == username)

    # ---------- HTTP plumbing ----------

    def _handler(self) -> Any:
        fake = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args: Any) -> None:
                pass

            def _do(self) -> None:
                parts = urlsplit(self.path)
                length = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(length) if length else b""
                body = json.loads(raw.decode("utf-8")) if raw else None
                cookies = http.cookies.SimpleCookie(self.headers.get("Cookie") or "")
                jar = {k: v.value for k, v in cookies.items()}
                with fake.lock:
                    fake.log.append((self.command, parts.path))
                    status, payload, set_cookies = fake.route(
                        self.command, parts.path, parse_qs(parts.query), body, jar, self.headers)
                data = b"" if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
                self.send_response(status)
                for c in set_cookies:
                    self.send_header("Set-Cookie", c)
                if data:
                    self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            do_GET = do_POST = do_PUT = do_DELETE = _do

        return Handler

    @staticmethod
    def error(status: int, code: str, **extra: Any) -> Tuple[int, Any, List[str]]:
        return status, {"code": code, "message": code.lower(), "requestId": "req-1", **extra}, []

    def route(self, method: str, path: str, query: Dict[str, List[str]], body: Any, jar: Dict[str, str],
              headers: Any) -> Tuple[int, Any, List[str]]:
        for pattern, left in list(self.faults.items()):
            m, rx = pattern.split(" ", 1)
            if left > 0 and m == method and re.fullmatch(rx, path):
                self.faults[pattern] = left - 1
                return self.error(500, "INTERNAL_ERROR")
        if path == "/api/health":
            return 200, {"status": "UP"}, []
        if path == "/api/auth/csrf":
            return 204, None, [f"XSRF-TOKEN={secrets.token_hex(8)}; Path=/"]
        if method != "GET":
            if headers.get("X-XSRF-TOKEN") != jar.get("XSRF-TOKEN") or not jar.get("XSRF-TOKEN"):
                return self.error(403, "CSRF_INVALID")
            key = f"{method} {path}"
            if key in self.csrf_reject_once:
                self.csrf_reject_once.discard(key)
                return self.error(403, "CSRF_INVALID")
        if path == "/api/auth/login":
            user = next((u for u in self.users if u["username"].lower() == body["username"].lower()), None)
            if user is None or user["password"] != body["password"] or user["username"] in self.reject_login:
                return self.error(401, "BAD_CREDENTIALS")
            if not user["enabled"]:
                return self.error(403, "ACCOUNT_DISABLED")
            token = secrets.token_hex(8)
            if self.no_session_cookie:
                return 200, self.public_user(user), []
            self.sessions[token] = user["id"]
            return 200, self.public_user(user), [f"BI_SESSION={token}; Path=/; HttpOnly"]
        me = next((u for u in self.users if u["id"] == self.sessions.get(jar.get("BI_SESSION", ""))), None)
        if me is None:
            return self.error(401, "UNAUTHENTICATED")
        if path == "/api/auth/logout":
            self.sessions.pop(jar.get("BI_SESSION", ""), None)
            return 204, None, []
        if path == "/api/auth/me":
            return 200, self.public_user(me), []
        return self.resource(method, path, query, body, me)

    @staticmethod
    def public_user(u: Dict[str, Any]) -> Dict[str, Any]:
        return {k: v for k, v in u.items() if k != "password"}

    @staticmethod
    def page(items: List[Dict[str, Any]], query: Dict[str, List[str]], key: str = "name") -> Dict[str, Any]:
        needle = (query.get("q") or [""])[0].strip().lower()
        hits = [i for i in items if needle in str(i[key]).lower()]
        if query.get("sort"):  # validated in `resource`; the fake's list order is creation order
            field, direction = query["sort"][0].split(",")
            if field != "createdAt":
                hits.sort(key=lambda i: str(i.get(field)))
            if direction == "desc":
                hits.reverse()
        page = int((query.get("page") or ["1"])[0])
        size = int((query.get("size") or ["20"])[0])
        assert 1 <= size <= 100, size
        return {"items": hits[(page - 1) * size: page * size], "page": page, "size": size, "total": len(hits)}

    def may_use(self, me: Dict[str, Any], datasource_id: int) -> bool:
        """US-95: admins, and editors when the datasource is open to all of them or granted to this one."""
        ds = self.find(self.datasources, str(datasource_id))
        return me["role"] == "ADMIN" or (me["role"] == "EDITOR" and ds is not None and (
            ds["accessMode"] == "ALL_EDITORS" or me["id"] in self.grants[ds["id"]]))

    @staticmethod
    def may_see(me: Dict[str, Any], item: Dict[str, Any]) -> bool:
        return item["visibility"] == "ALL_USERS" or me["role"] == "ADMIN" or item["ownerId"] == me["id"]

    @staticmethod
    def created(item: Dict[str, Any]) -> Dict[str, Any]:
        """Create response; `new_visibility` None leaves the field out of it."""
        return {k: v for k, v in item.items() if k != "visibility" or v is not None}

    def set_visibility(self, kind: str, rid: str, path: str, body: Any,
                       me: Dict[str, Any]) -> Tuple[int, Any, List[str]]:
        self.visibility_puts.append((path, body, me["id"]))
        item = self.find(self.collections()[kind], rid)
        if item is None:
            return self.error(404, "NOT_FOUND")
        if me["role"] != "ADMIN" and item["ownerId"] != me["id"]:
            return self.error(403, "FORBIDDEN")
        if body["version"] != item["version"]:
            return self.error(409, "VERSION_CONFLICT")
        if not self.visibility_ignored:
            item["visibility"] = body["visibility"]
            if kind == "reports":
                self.readers[item["id"]] = self.saved_readers(body["userIds"])
        item["version"] += 1
        return 200, self.settings(item), []

    def settings(self, item: Dict[str, Any]) -> Dict[str, Any]:
        return {"visibility": item["visibility"], "version": item["version"],
                "users": [{"userId": u} for u in self.readers.get(item["id"], [])]}

    def access(self, ds: Dict[str, Any]) -> Dict[str, Any]:
        users = [u for u in self.users if u["id"] in self.grants[ds["id"]]]
        return {"accessMode": ds["accessMode"], "version": ds["version"],
                "grants": [{"userId": u["id"], "username": u["username"], "role": u["role"]} for u in users]}

    def find(self, items: List[Dict[str, Any]], rid: str) -> Optional[Dict[str, Any]]:
        return next((i for i in items if i["id"] == int(rid)), None)

    # ---------- resources ----------

    def resource(self, method: str, path: str, query: Dict[str, List[str]], body: Any,
                 me: Dict[str, Any]) -> Tuple[int, Any, List[str]]:
        m = re.fullmatch(r"/api/(\w+)(?:/(\d+))?(?:/([\w-]+))?(?:/([\w-]+))?", path)
        if not m:
            return self.error(404, "NOT_FOUND")
        kind, rid, action, action2 = m.groups()
        if method == "GET" and rid is None and action is None and kind in SORT_FIELDS:
            self.list_queries.append((path, query))
            sort = query.get("sort")
            if sort is not None:
                field, _, direction = sort[0].partition(",")
                if len(sort) != 1 or field not in SORT_FIELDS[kind] or direction not in ("asc", "desc"):
                    return self.error(400, "VALIDATION_FAILED")
        if method == "DELETE" and rid is not None and action is None:
            return self.delete(kind, rid, me)
        if kind == "users":
            if method == "GET" and rid is None:
                return 200, self.page([self.public_user(u) for u in self.users], query, "username"), []
            if method == "POST" and rid is None:
                if any(u["username"].lower() == body["username"].lower() for u in self.users):
                    return self.error(409, "DUPLICATE_NAME")
                user = self._user(body["username"], body["displayName"], body["role"], body["password"])
                self.users.append(user)
                return 201, self.public_user(user), []
            user = self.find(self.users, rid)
            if user is None:
                return self.error(404, "NOT_FOUND")
            if action == "disable":
                user["enabled"] = False
            elif action == "enable":
                user["enabled"] = True
            elif action == "reset-password":
                user["password"] = body["newPassword"]
            user["version"] += 1
            return 200, self.public_user(user), []
        if kind == "datasources":
            if method == "GET" and rid is None:
                return 200, self.page(self.datasources, query), []
            if method == "POST" and rid is None:
                if any(d["name"].lower() == body["name"].lower() for d in self.datasources):
                    return self.error(409, "DUPLICATE_NAME")
                ds = {k: v for k, v in body.items() if k != "password"}
                ds.update(id=self.new_id(), ownerId=me["id"], ownerName=me["displayName"], version=0,
                          accessMode="GRANTED",
                          privilege={"level": "READ_ONLY", "findings": []},
                          sync={"status": self.sync_result, "truncated": False})
                if self.sync_result == "FAILED":
                    ds["sync"]["errorMessage"] = "fake failure"
                self.datasources.append(ds)
                self.grants[ds["id"]] = []
                return 201, ds, []
            ds = self.find(self.datasources, rid)
            if ds is None:
                return self.error(404, "NOT_FOUND")
            if action in ("access", "sync") and method != "PUT":
                self.interfere(action, ds)
            if action == "access":
                if me["role"] != "ADMIN":
                    return self.error(403, "FORBIDDEN")
                if method == "PUT":
                    if body["version"] != ds["version"]:
                        return self.error(409, "VERSION_CONFLICT")
                    roles = {u["id"]: u["role"] for u in self.users}
                    added = set(body["userIds"]) - set(self.grants[ds["id"]])
                    if len(set(body["userIds"])) != len(body["userIds"]) or any(roles.get(u) != "EDITOR" for u in added):
                        return self.error(400, "VALIDATION_FAILED")
                    ds["accessMode"] = body["accessMode"]
                    self.grants[ds["id"]] = body["userIds"]
                    ds["version"] += 1
                return 200, self.access(ds), []
            if action == "sync":
                ds["sync"] = {"status": self.sync_result, "truncated": False}
                return 200, ds["sync"], []
            if self.sync_sequence:
                ds["sync"] = {"status": self.sync_sequence.pop(0), "truncated": False}
            return 200, ds, []
        if kind == "datasets":
            return self.dataset(method, rid, action, action2, query, body, me)
        if kind in ("charts", "dashboards", "reports") and action == "visibility" and method == "PUT":
            return self.set_visibility(kind, rid, path, body, me)
        if kind == "charts":
            if rid is None and action is None and method == "GET":
                return 200, self.page(self.charts, query), []
            if path == "/api/charts/preview":
                return 200, {"columns": [], "rows": [], "rowCount": 0, "truncated": False, "limit": 1000}, []
            if method == "POST" and rid is None:
                spec = body["spec"]
                if self.find(self.datasets, str(spec["datasetId"])) is None:
                    return self.error(422, "CHART_SPEC_INVALID", details={"path": "datasetId",
                                                                          "reason": "DATASET_NOT_FOUND"})
                if not self.may_use(me, self.find(self.datasets, str(spec["datasetId"]))["datasourceId"]):
                    return self.error(403, "DATASOURCE_NOT_GRANTED")
                chart = {"id": self.new_id(), "name": body["name"], "description": body.get("description"),
                         "chartType": spec["chartType"], "datasetId": spec["datasetId"], "spec": spec,
                         "visibility": self.new_visibility["charts"],
                         "ownerId": me["id"], "ownerName": me["displayName"], "version": 0}
                self.charts.append(chart)
                return 201, self.created(chart), []
            chart = self.find(self.charts, rid)
            return (200, chart, []) if chart else self.error(404, "NOT_FOUND")
        if kind == "dashboards":
            if method == "GET" and rid is None:
                return 200, self.page(self.dashboards, query), []
            if method == "POST" and rid is None:
                for item in body["layout"]:
                    chart = self.find(self.charts, str(item["chartId"]))
                    if chart is None or not self.may_see(me, chart):
                        return self.error(400, "VALIDATION_FAILED")
                dash = dict(body, id=self.new_id(), visibility=self.new_visibility["dashboards"],
                            ownerId=me["id"], ownerName=me["displayName"], version=0)
                self.dashboards.append(dash)
                return 201, self.created(dash), []
            dash = self.find(self.dashboards, rid)
            return (200, dash, []) if dash else self.error(404, "NOT_FOUND")
        if kind == "reports":
            if method == "GET" and rid is None:
                return 200, self.page([{k: v for k, v in r.items() if k != "template"} for r in self.reports], query), []
            if method == "POST" and rid is None:
                for dataset_id in used_datasets(body["template"]):
                    dataset = self.find(self.datasets, str(dataset_id))
                    if dataset is None:
                        return self.error(422, "REPORT_INVALID")
                    if not self.may_use(me, dataset["datasourceId"]):
                        return self.error(403, "DATASOURCE_NOT_GRANTED")
                if action == "preview":
                    return 200, {"rowCount": 0, "columnCount": 0, "cells": [], "styles": [], "notices": []}, []
                report = {"id": self.new_id(), "name": body["name"], "description": body.get("description"),
                          "template": body["template"], "visibility": "UNPUBLISHED",
                          "ownerId": me["id"], "ownerName": me["displayName"], "version": self.report_version}
                self.reports.append(report)
                response = {k: v for k, v in report.items() if k != "template"}
                self.after_report(report)
                return 201, response, []
            report = self.find(self.reports, rid)
            if report is None:
                return self.error(404, "NOT_FOUND")
            return 200, self.settings(report) if action == "visibility" else report, []
        return self.error(404, "NOT_FOUND")

    def collections(self) -> Dict[str, List[Dict[str, Any]]]:
        return {"users": self.users, "datasources": self.datasources, "datasets": self.datasets,
                "charts": self.charts, "dashboards": self.dashboards, "reports": self.reports}

    @staticmethod
    def ref(rtype: str, item: Dict[str, Any]) -> Dict[str, Any]:
        return {"type": rtype, "id": item["id"], "name": item["name"], "ownerId": item["ownerId"],
                "ownerName": item["ownerName"]}

    def referrers(self, kind: str, target: Dict[str, Any]) -> List[Dict[str, Any]]:
        """Reference protection as in the backend (US-72): who still points at `target`."""
        tid = target["id"]
        if kind == "charts":
            return [self.ref("DASHBOARD", d) for d in self.dashboards
                    if any(i["chartId"] == tid for i in d.get("layout") or [])]
        if kind == "datasets":
            return ([self.ref("CHART", c) for c in self.charts if c["datasetId"] == tid]
                    + [self.ref("DASHBOARD", d) for d in self.dashboards
                       if any(f.get("datasetId") == tid for f in d.get("filters") or [])]
                    + [self.ref("REPORT", r) for r in self.reports if tid in used_datasets(r["template"])])
        if kind == "datasources":
            return [self.ref("DATASET", d) for d in self.datasets if d["datasourceId"] == tid]
        if kind == "users":
            return [self.ref(rtype, i) for rtype, items in (("DATASOURCE", self.datasources),
                                                            ("DATASET", self.datasets), ("CHART", self.charts),
                                                            ("DASHBOARD", self.dashboards), ("REPORT", self.reports))
                    for i in items if i["ownerId"] == tid]
        return []

    def delete(self, kind: str, rid: str, me: Dict[str, Any]) -> Tuple[int, Any, List[str]]:
        items = self.collections().get(kind)
        target = self.find(items, rid) if items is not None else None
        if target is None:
            return self.error(404, "NOT_FOUND")
        if kind == "users" and target["id"] == me["id"]:
            return self.error(400, "VALIDATION_FAILED")
        refs = self.referrers(kind, target)
        if refs:
            details: Dict[str, Any] = {"total": 0} if self.fk_fallback else {"references": refs[:50],
                                                                             "total": len(refs)}
            return self.error(409, "RESOURCE_IN_USE", details=details)
        items.remove(target)
        for grants in self.grants.values() if kind == "users" else ():
            grants[:] = [u for u in grants if u != target["id"]]
        return 204, None, []

    def make_fields(self, columns: List[Tuple[str, str]]) -> List[Dict[str, Any]]:
        fields = []
        for i, (name, dtype) in enumerate(columns, 1):
            numeric = dtype in ("INTEGER", "DECIMAL")
            fields.append({"id": self.new_id(), "columnName": name, "ordinal": i, "dataType": dtype,
                           "displayName": name, "role": "MEASURE" if numeric else "DIMENSION",
                           "defaultAggregation": "SUM" if numeric else None, "hidden": dtype == "UNKNOWN",
                           "description": None})
        return fields

    def dataset(self, method: str, rid: Optional[str], action: Optional[str], action2: Optional[str],
                query: Dict[str, List[str]],
                body: Any, me: Dict[str, Any]) -> Tuple[int, Any, List[str]]:
        if rid is None and action is None:
            if method == "GET":
                summaries = [{k: v for k, v in d.items() if k not in ("fields", "sql")} for d in self.datasets]
                return 200, self.page(summaries, query), []
            columns = table_columns(body["table"])
            return self.add_dataset(body, me, "TABLE", columns)
        if rid is None and action == "sql" and action2 == "dry-run":
            return 200, {"columns": [], "rows": []}, []
        if rid is None and action == "sql":
            return self.add_dataset(body, me, "SQL", SQL_COLUMNS["D4" if "regions" in body["sql"] else "D5"])
        ds = self.find(self.datasets, rid)
        if ds is None:
            return self.error(404, "NOT_FOUND")
        if not self.may_use(me, ds["datasourceId"]):
            return self.error(403, "DATASOURCE_NOT_GRANTED")
        if method == "PUT":
            if body["version"] != ds["version"]:
                return self.error(409, "VERSION_CONFLICT")
            by_id = {f["id"]: f for f in ds["fields"]}
            assert sorted(by_id) == sorted(f["id"] for f in body["fields"])
            for f in body["fields"]:
                by_id[f["id"]].update({k: f.get(k) for k in ("displayName", "role", "defaultAggregation", "hidden",
                                                              "description")})
            ds["name"], ds["description"] = body["name"], body.get("description")
            ds["version"] += 1
        return 200, self.dataset_detail(ds, me), []

    @staticmethod
    def dataset_detail(ds: Dict[str, Any], me: Dict[str, Any]) -> Dict[str, Any]:
        """Only admins see the SQL (US-33)."""
        return ds if me["role"] == "ADMIN" else {k: v for k, v in ds.items() if k != "sql"}

    def add_dataset(self, body: Any, me: Dict[str, Any], kind: str,
                    columns: List[Tuple[str, str]]) -> Tuple[int, Any, List[str]]:
        if not self.may_use(me, body["datasourceId"]):
            return self.error(403, "DATASOURCE_NOT_GRANTED")
        ds = {"id": self.new_id(), "name": body["name"], "description": body.get("description"), "kind": kind,
              "datasourceId": body["datasourceId"], "ownerId": me["id"], "ownerName": me["displayName"],
              "datasourceName": self.find(self.datasources, str(body["datasourceId"]))["name"],
              "source": {"schema": body["schema"], "table": body["table"]} if kind == "TABLE" else None,
              "version": 0, "fields": self.make_fields(columns)}
        if kind == "SQL":
            ds["sql"] = body["sql"].strip()
        self.datasets.append(ds)
        return 201, self.dataset_detail(ds, me), []


# ====================================================================================================
# helpers
# ====================================================================================================


class SeedCase(unittest.TestCase):
    def setUp(self) -> None:
        self.fake = FakeBI()
        self.addCleanup(self.fake.close)
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.env_file = Path(tmp.name) / ".env"
        self.env_file.write_text("", encoding="utf-8")
        self.environ = {"BI_ADMIN_USERNAME": "admin", "BI_ADMIN_PASSWORD": ADMIN_PW,
                        "SAMPLE_PG_READER_PASSWORD": PG_PW, "SAMPLE_MYSQL_READER_PASSWORD": MYSQL_PW,
                        "DEMO_USER_PASSWORD": DEMO_PW}
        self.outputs: List[str] = []
        old = sd.SYNC_POLL_SECONDS, sd.SYNC_TIMEOUT_SECONDS
        sd.SYNC_POLL_SECONDS, sd.SYNC_TIMEOUT_SECONDS = 0.001, 0.2
        self.addCleanup(lambda: setattr(sd, "SYNC_POLL_SECONDS", old[0]) or setattr(sd, "SYNC_TIMEOUT_SECONDS", old[1]))
        self.addCleanup(self.assert_no_secret_printed)

    def run_seed(self, *extra: str, environ: Optional[Dict[str, str]] = None, base_url: Optional[str] = None,
                 tty: bool = False) -> Tuple[int, str, str]:
        out, err = io.StringIO(), io.StringIO()
        argv = ["--base-url", base_url or self.fake.base_url, "--env-file", str(self.env_file), *extra]
        code = sd.main(argv, environ=self.environ if environ is None else environ, out=out, err=err,
                       stdin_isatty=lambda: tty)
        self.outputs += [out.getvalue(), err.getvalue()]
        return code, out.getvalue(), err.getvalue()

    def assert_no_secret_printed(self) -> None:
        for text in self.outputs:
            for secret in SECRETS:
                self.assertNotIn(secret, text)

    def line(self, out: str, name: str) -> str:
        return next(l for l in out.splitlines() if re.search(rf"\] \S+ {re.escape(name)}( \(#\d+\))?$", l))

    def status_of(self, out: str, name: str) -> str:
        return re.match(r"^\[([^\]]+)\]", self.line(out, name)).group(1)

    def seed_full(self) -> None:
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.fake.log.clear()


def chart_by_name(name: str) -> Dict[str, Any]:
    return next(c for c in sd.CHARTS if c["name"] == name)


# ====================================================================================================
# manifest (static)
# ====================================================================================================


class ManifestTest(unittest.TestCase):
    def test_counts_match_cr(self) -> None:
        self.assertEqual((len(sd.USERS), len(sd.DATASOURCES), len(sd.DATASETS), len(sd.CHARTS), len(sd.DASHBOARDS),
                          len(sd.REPORTS)), (4, 2, 5, 22, 3, 4))
        self.assertEqual(sum(len(d["filters"]) for d in sd.DASHBOARDS), 9)
        self.assertEqual({c["type"] for c in sd.CHARTS}, {"TABLE", "BAR", "LINE", "KPI", "PIE"})

    def test_names_prefix_length_unique(self) -> None:
        for kind, items in (("datasource", sd.DATASOURCES), ("dataset", sd.DATASETS), ("chart", sd.CHARTS),
                            ("dashboard", sd.DASHBOARDS), ("report", sd.REPORTS)):
            names = [i["name"] for i in items]
            self.assertEqual(len(names), len(set(names)), kind)
            for name in names:
                self.assertTrue(name.startswith(sd.PREFIX), name)
                self.assertTrue(1 <= len(name) <= 64 and name == name.strip(), name)
            for i in items:
                desc = i.get("description") or ""
                self.assertTrue(desc.startswith("本资源展示：") and len(desc) <= 500, i["name"])
        usernames = [u["username"] for u in sd.USERS]
        self.assertEqual(len({u.lower() for u in usernames}), len(usernames))
        for u in usernames:
            self.assertRegex(u, r"^demo-[A-Za-z0-9_.-]{1,27}$")
        self.assertEqual(sd.EDITOR_USERNAME, sd.USERS[0]["username"])

    def test_cross_references_resolve(self) -> None:
        ds_keys = {d["key"] for d in sd.DATASOURCES}
        datasets = {d["key"]: d for d in sd.DATASETS}
        charts = {c["key"]: c for c in sd.CHARTS}
        for d in sd.DATASETS:
            self.assertIn(d["datasource"], ds_keys)
            self.assertIn(d["owner"], (sd.ADMIN, sd.EDITOR))
            if d["kind"] == "SQL":
                self.assertEqual(d["owner"], sd.ADMIN, "SQL datasets are ADMIN only")
        for c in sd.CHARTS:
            self.assertIn(c["dataset"], datasets, c["key"])
            cols = set(dataset_columns(datasets[c["dataset"]]))
            missing = set(sd.spec_columns(c["spec"])) - cols
            self.assertFalse(missing, f"{c['key']} uses unknown columns {missing}")
        for edit_col in sd.SALES_FIELD_EDITS:
            self.assertIn(edit_col, [n for n, _ in table_columns("sales_orders")])
        for db in sd.DASHBOARDS:
            layout_keys = [i["chart"] for i in db["layout"]]
            self.assertEqual(len(layout_keys), len(set(layout_keys)), db["key"])
            for key in layout_keys:
                self.assertIn(key, charts)
                if db["owner"] == sd.EDITOR:
                    pass  # editors may place other people's charts (US-62)
            filter_ids = [f["id"] for f in db["filters"]]
            self.assertEqual(len(filter_ids), len(set(filter_ids)), db["key"])
            for f in db["filters"]:
                self.assertRegex(f["id"], r"^[A-Za-z0-9_-]{1,64}$")
                self.assertTrue(1 <= len(f["name"]) <= 64)
                self.assertIn(f["dataset"], datasets)
                self.assertIn(f["column"], dataset_columns(datasets[f["dataset"]]))
                for ex in f["excluded"]:
                    self.assertIn(ex, layout_keys, f"{db['key']}.{f['id']} excludes a chart not on the layout")

    def test_reports_are_the_contract_samples_apart_from_their_looks(self) -> None:
        """#680: sources, bindings, parents and formulas of T1～T4, so the numbers checked on three databases apply."""
        fixture = json.loads((SAMPLES / "dataset-fixture.json").read_text(encoding="utf-8"))
        tables = {d["id"]: d["table"] for d in fixture["datasets"]}
        columns = {f["id"]: (d["table"], f["columnName"]) for d in fixture["datasets"] for f in d["fields"]}
        # the demo content has no dataset on `regions`: the same regions and managers come from D1 and D4
        tables_of = {"D1": "sales_orders", "D4": "regions"}

        def manifest(value: Any) -> Any:
            if isinstance(value, sd.Ds):
                return tables_of[value.key]
            if isinstance(value, sd.Col):
                column = "region_name" if (value.dataset, value.name) == ("D4", "region") else value.name
                return tables_of[value.dataset], column
            if isinstance(value, dict):
                return {k: manifest(v) for k, v in value.items()}
            return [manifest(v) for v in value] if isinstance(value, list) else value

        def sample(value: Any) -> Any:
            if isinstance(value, dict):
                return {k: tables[v] if k == "datasetId" else columns[v] if k == "fieldId" else sample(v)
                        for k, v in value.items()}
            return [sample(v) for v in value] if isinstance(value, list) else value

        def bare(template: Dict[str, Any]) -> Dict[str, Any]:
            out = {k: v for k, v in template.items() if k not in ("columnWidths", "page")}
            out["cells"] = [{k: v for k, v in c.items() if k not in ("style", "conditions")} for c in template["cells"]]
            return out

        self.assertEqual([r["sample"] for r in sd.REPORTS],
                         ["t1-with-parameter", "t2-crosstab", "t3-multi-source", "t4-monthly-page"])
        for r in sd.REPORTS:
            with self.subTest(report=r["key"]):
                expected = bare(sample(json.loads((SAMPLES / "valid" / f"{r['sample']}.json").read_text(encoding="utf-8"))
                                       ["template"]))
                if r["key"] == "R1":
                    option = expected["parameters"][1]["optionSource"]
                    self.assertEqual(option, {"datasetId": "regions", "fieldId": ("regions", "region_name")})
                    option.update(datasetId="sales_orders", fieldId=("sales_orders", "region"))
                if r["key"] == "R3":
                    expected["cells"][0]["columnSpan"] = 7  # the title is merged
                self.assertEqual(bare(manifest(r["template"])), expected)

    def test_reports_show_conditions_and_restricted_visibility(self) -> None:
        conditions = {r["key"]: sum(len(c.get("conditions", [])) for c in r["template"]["cells"]) for r in sd.REPORTS}
        self.assertEqual(conditions, {"R1": 0, "R2": 2, "R3": 5, "R4": 1})
        self.assertEqual({r["key"]: r["visibleTo"] for r in sd.REPORTS}, {"R1": [], "R2": [], "R3": [], "R4": ["U3"]})
        self.assertEqual({r["key"]: r["owner"] for r in sd.REPORTS},
                         {"R1": sd.EDITOR, "R2": sd.ADMIN, "R3": sd.ADMIN, "R4": sd.EDITOR})
        datasets = {d["key"]: d for d in sd.DATASETS}
        for r in sd.REPORTS:
            self.assertEqual({p.dataset for p in sd._walk(r["template"]) if isinstance(p, sd.Col)},
                             set(sd.report_datasets(r["template"])), r["key"])
            for p in sd._walk(r["template"]):
                if isinstance(p, sd.Col):
                    self.assertIn(p.name, dataset_columns(datasets[p.dataset]), r["key"])

    def test_every_chart_is_on_a_dashboard_except_c21(self) -> None:
        placed = {i["chart"] for db in sd.DASHBOARDS for i in db["layout"]}
        self.assertEqual({c["key"] for c in sd.CHARTS} - placed, {"C21"})

    def test_layout_bounds(self) -> None:
        for db in sd.DASHBOARDS:
            for i in db["layout"]:
                self.assertLessEqual(i["x"] + i["w"], 12, (db["key"], i))
                self.assertGreaterEqual(i["w"], 2)
                self.assertGreaterEqual(i["h"], 2)
                self.assertTrue(0 <= i["x"] <= 10 and 0 <= i["y"] <= 1000 and i["h"] <= 24)

    def test_specs_and_templates_match_the_contract_ajv(self) -> None:
        """R2 (structure) through the same Ajv + Redocly setup as check_spec_samples.py, fake field IDs."""
        if shutil.which("npx") is None:
            self.skipTest("npx not available")
        import check_spec_samples
        import contract_scope
        try:
            contract = contract_scope.load_contract(contract_scope.DEFAULT_CONTRACT)
        except (subprocess.CalledProcessError, OSError) as exc:
            self.skipTest(f"Redocly not available: {exc}")
        with tempfile.TemporaryDirectory() as tmp:
            schema_file = Path(tmp) / "schema.json"
            schema = check_spec_samples.wrapper_schema(contract)
            schema_file.write_text(json.dumps(schema, ensure_ascii=False), encoding="utf-8")
            report_schema_file = Path(tmp) / "report-schema.json"
            schema["properties"]["spec"] = {"$ref": "#/components/schemas/ReportTemplate"}
            report_schema_file.write_text(json.dumps(schema, ensure_ascii=False), encoding="utf-8")
            files = []
            for i, c in enumerate(sd.CHARTS):
                fields = {name: 1000 + n for n, name in enumerate(dict.fromkeys(sd.spec_columns(c["spec"])))}
                path = Path(tmp) / f"{c['key']}.json"
                path.write_text(json.dumps({"spec": sd.build_spec(c, 1 + i, fields)}, ensure_ascii=False),
                                encoding="utf-8")
                files.append(path)
            datasets = {}
            for i, d in enumerate(sd.DATASETS, 1):
                datasets[d["key"]] = sd.Record(d["key"], "dataset", d["name"])
                datasets[d["key"]].id = i
                datasets[d["key"]].detail = {"fields": [{"columnName": c, "id": 100 * i + n}
                                                        for n, c in enumerate(dataset_columns(d))]}
            templates = []
            for r in sd.REPORTS:
                template, missing = sd.build_template(r["template"], datasets)
                self.assertEqual(missing, [], r["key"])
                templates.append(Path(tmp) / f"{r['key']}.json")
                templates[-1].write_text(json.dumps({"spec": template}, ensure_ascii=False), encoding="utf-8")
            try:
                ok = check_spec_samples.ajv_test(schema_file, files, True)
                templates_ok = check_spec_samples.ajv_test(report_schema_file, templates, True)
            except check_spec_samples.ToolError as exc:
                self.skipTest(f"ajv-cli not available: {exc}")
            self.assertTrue(ok, "some manifest chart spec fails the ChartSpec schema (see output above)")
            self.assertTrue(templates_ok, "some manifest report fails the ReportTemplate schema (see output above)")


def pep701_problems(source: str) -> List[str]:
    """f-string syntax that only Python 3.12+ accepts (PEP 701) and `feature_version` does not catch:
    a quote inside a replacement field equal to the enclosing (non-triple) quote, a backslash or a
    comment inside a replacement field. Needs the 3.12+ tokenizer (FSTRING_START tokens); on older
    interpreters such source does not parse at all, so `ast.parse` already fails there."""
    if not hasattr(tokenize, "FSTRING_START"):
        return []
    problems: List[str] = []
    open_quotes: List[str] = []  # quote of every enclosing f-string, innermost last
    for tok in tokenize.generate_tokens(io.StringIO(source).readline):
        where = f"line {tok.start[0]}"
        if tok.type == tokenize.FSTRING_START:
            quote = tok.string.lstrip("fFrRbB")
            if any(len(q) == 1 and q == quote[0] for q in open_quotes):
                problems.append(f"{where}: nested f-string reuses the enclosing quote")
            open_quotes.append(quote)
        elif tok.type == tokenize.FSTRING_END:
            open_quotes.pop()
        elif open_quotes and tok.type != tokenize.FSTRING_MIDDLE:
            if tok.type == tokenize.STRING:
                quote = tok.string.lstrip("fFrRbBuU")[:1]
                if any(len(q) == 1 and q == quote for q in open_quotes):
                    problems.append(f"{where}: string in a replacement field reuses the enclosing quote")
            if "\\" in tok.string:
                problems.append(f"{where}: backslash in a replacement field")
            if tok.type == tokenize.COMMENT:
                problems.append(f"{where}: comment in a replacement field")
    return problems


PEP701_BAD = [
    'x = f"{d["a"]}"\n',
    "x = f'{f'{a}'}'\n",
    "x = f\"{'\\n'.join(a)}\"\n",
    'x = f"{a  # c\n}"\n',
]
PEP701_GOOD = [
    "x = f\"{d['a']}\"\n",
    'x = f"""{d["a"]}"""\n',
    'x = f"{a!r:>{w}}"\n',
]


class CompatTest(unittest.TestCase):
    """Python 3.9 compatibility (CR-001 §3.5). Limits: CI runs 3.12, and `feature_version=(3, 9)` only
    applies the 3.9 grammar rules the running parser still knows, so PEP 701 f-strings are checked
    separately with the tokenizer (`pep701_problems`) and post-3.9 stdlib APIs with a deny-list. A
    manual run on Python 3.9 (macOS /usr/bin/python3) stays on the review checklist."""

    SOURCE = (Path(__file__).resolve().parent / "seed_demo.py").read_text(encoding="utf-8")

    def test_parses_as_python_39(self) -> None:
        ast.parse(self.SOURCE, feature_version=(3, 9))

    def test_no_pep701_fstrings(self) -> None:
        self.assertEqual(pep701_problems(self.SOURCE), [])

    @unittest.skipIf(sys.version_info < (3, 12), "PEP 701 samples only tokenize on 3.12+")
    def test_pep701_checker_catches_312_only_fstrings(self) -> None:
        for bad in PEP701_BAD:
            self.assertTrue(pep701_problems(bad), bad)
        for good in PEP701_GOOD:
            self.assertEqual(pep701_problems(good), [], good)

    def test_future_annotations_first(self) -> None:
        body = ast.parse(self.SOURCE).body
        first = body[1] if isinstance(body[0], ast.Expr) else body[0]  # after the docstring
        self.assertIsInstance(first, ast.ImportFrom)
        self.assertEqual((first.module, [a.name for a in first.names]), ("__future__", ["annotations"]))

    def test_no_post_39_stdlib_api(self) -> None:
        for banned in ("datetime.UTC", "tomllib", "strict=", ".bit_count(", "match ", "ExceptionGroup"):
            self.assertNotIn(banned, self.SOURCE)

    def test_no_password_argument(self) -> None:
        options = [a.option_strings for a in sd.build_parser()._actions]
        self.assertFalse([o for opts in options for o in opts if "password" in o and "reset" not in o])


# ====================================================================================================
# configuration
# ====================================================================================================


class EnvParseTest(unittest.TestCase):
    def test_subset_rules(self) -> None:
        text = "\n".join([
            "# comment",
            "   # indented comment",
            "",
            "BI_ADMIN_USERNAME = admin  ",
            "  DEMO_USER_PASSWORD=Demo-Passw0rd",
            "OTHER_KEY='ignored $ # value'",
            "not a key line",
            "1BAD=x",
            "BI_HTTP_PORT=18100",
        ])
        self.assertEqual(sd.parse_env_text(text), {"BI_ADMIN_USERNAME": "admin",
                                                   "DEMO_USER_PASSWORD": "Demo-Passw0rd", "BI_HTTP_PORT": "18100"})

    def test_comment_only_value_is_empty(self) -> None:
        text = "DEMO_USER_PASSWORD= # 注释\nBI_ADMIN_PASSWORD=\t#x\nBI_ADMIN_USERNAME=#admin\n"
        self.assertEqual(sd.parse_env_text(text), {"DEMO_USER_PASSWORD": "", "BI_ADMIN_PASSWORD": "",
                                                   "BI_ADMIN_USERNAME": "#admin"})

    def test_value_problems(self) -> None:
        self.assertIsNone(sd.env_value_problem("plain-Value1#notacomment"))
        for bad in ("'quoted'", '"quoted"', "a$b", "value #comment", "value\t#c"):
            self.assertIsNotNone(sd.env_value_problem(bad), bad)

    def test_demo_password_rules(self) -> None:
        self.assertIsNone(sd.demo_password_problem("Demo-Passw0rd"))
        for bad in ("change-me-Demo1", "short1A", "a" * 65 + "1", "lettersonly", "12345678", "密码" * 23 + "a1"):
            self.assertIsNotNone(sd.demo_password_problem(bad), bad)

    def test_local_target(self) -> None:
        for url in ("http://localhost:8080", "http://127.0.0.1:1", "http://[::1]:8080", "https://LOCALHOST"):
            sd.check_target(url, False, False)
        for url in ("http://localhost.example.com", "http://127.0.0.1.nip.io:80", "http://10.0.0.1"):
            with self.assertRaises(sd.ConfigError, msg=url):
                sd.check_target(url, False, False)
        sd.check_target("https://bi.example.com", True, False)
        with self.assertRaises(sd.ConfigError):
            sd.check_target("http://bi.example.com", True, False)
        sd.check_target("http://bi.example.com", True, True)
        for bad in ("ftp://localhost", "localhost:8080", "http://user:pw@localhost", "http://localhost/?a=1"):
            with self.assertRaises(sd.ConfigError, msg=bad):
                sd.check_target(bad, True, True)


class PreflightTest(SeedCase):
    def assert_rejected(self, code: int, err: str, needle: str) -> None:
        self.assertEqual(code, 2, err)
        self.assertIn(needle, err)
        self.assertEqual(self.fake.writes(), [], "no write request (not even login) before config is valid")

    def test_missing_demo_password(self) -> None:
        env = dict(self.environ)
        del env["DEMO_USER_PASSWORD"]
        code, _, err = self.run_seed(environ=env)
        self.assert_rejected(code, err, "DEMO_USER_PASSWORD")
        self.assertEqual(self.fake.log, [])

    def test_change_me_demo_password(self) -> None:
        code, _, err = self.run_seed(environ=dict(self.environ, DEMO_USER_PASSWORD="change-me-Demo1"))
        self.assert_rejected(code, err, "change-me")

    def test_env_file_values_rejected(self) -> None:
        env = dict(self.environ)
        del env["DEMO_USER_PASSWORD"], env["SAMPLE_PG_READER_PASSWORD"], env["BI_ADMIN_PASSWORD"]
        self.env_file.write_text("DEMO_USER_PASSWORD='Demo-Passw0rd'\nSAMPLE_PG_READER_PASSWORD=pa$$\n"
                                 "BI_ADMIN_PASSWORD=Admin-Passw0rd # old\n", encoding="utf-8")
        code, _, err = self.run_seed(environ=env)
        self.assertEqual(code, 2)
        for key in ("DEMO_USER_PASSWORD", "SAMPLE_PG_READER_PASSWORD", "BI_ADMIN_PASSWORD"):
            self.assertIn(f".env 中 {key}", err)
        self.assertIn("进程环境变量", err)
        self.assertEqual(self.fake.log, [])

    def test_comment_only_env_value_counts_as_missing(self) -> None:
        env = dict(self.environ)
        del env["DEMO_USER_PASSWORD"]
        self.env_file.write_text("DEMO_USER_PASSWORD= # 演示密码\n", encoding="utf-8")
        code, _, err = self.run_seed(environ=env)
        self.assertEqual(code, 2)
        self.assertIn("缺少 DEMO_USER_PASSWORD", err)
        self.assertEqual(self.fake.log, [])

    def test_no_session_cookie_suggests_https(self) -> None:
        self.fake.no_session_cookie = True
        code, _, err = self.run_seed()
        self.assertEqual(code, 2)
        self.assertIn("改用 https", err)
        self.assertEqual(self.fake.writes(), [("POST", "/api/auth/login")])

    def test_process_env_wins_over_env_file(self) -> None:
        self.env_file.write_text("DEMO_USER_PASSWORD='bad $ value'\nBI_ADMIN_PASSWORD=Wrong-Passw0rd\n",
                                 encoding="utf-8")
        code, out, err = self.run_seed("--dry-run")
        self.assertEqual(code, 0, out + err)

    def test_env_file_is_read(self) -> None:
        self.env_file.write_text("\n".join(f"{k} = {v}" for k, v in self.environ.items()), encoding="utf-8")
        code, out, err = self.run_seed("--dry-run", environ={})
        self.assertEqual(code, 0, out + err)

    def test_missing_env_file_given_explicitly(self) -> None:
        out, err = io.StringIO(), io.StringIO()
        code = sd.main(["--base-url", self.fake.base_url, "--env-file", "/nonexistent/.env"], environ=self.environ,
                       out=out, err=err, stdin_isatty=lambda: False)
        self.assertEqual(code, 2)
        self.assertIn("找不到", err.getvalue())

    def test_remote_without_allow_remote(self) -> None:
        code, _, err = self.run_seed(base_url="http://localhost.example.com:8080")
        self.assert_rejected(code, err, "--allow-remote")

    def test_remote_http_without_insecure_flag(self) -> None:
        code, _, err = self.run_seed("--allow-remote", base_url="http://127.0.0.1.nip.io:8080")
        self.assert_rejected(code, err, "https")

    def test_admin_login_failure_is_not_retried(self) -> None:
        code, _, err = self.run_seed(environ=dict(self.environ, BI_ADMIN_PASSWORD="Wrong-Passw0rd1"))
        self.assertEqual(code, 2)
        self.assertIn("BAD_CREDENTIALS", err)
        self.assertIn("BI_ADMIN_PASSWORD=...", err)
        self.assertEqual(self.fake.writes(), [("POST", "/api/auth/login")])

    def test_admin_password_prompt_on_tty(self) -> None:
        env = dict(self.environ)
        del env["BI_ADMIN_PASSWORD"]
        code, _, err = self.run_seed(environ=env)
        self.assertEqual(code, 2)
        self.assertIn("BI_ADMIN_PASSWORD", err)
        original = sd.prompt_password
        sd.prompt_password = lambda prompt: ADMIN_PW
        self.addCleanup(setattr, sd, "prompt_password", original)
        code, out, err = self.run_seed("--dry-run", environ=env, tty=True)
        self.assertEqual(code, 0, out + err)

    def test_health_down(self) -> None:
        code, _, err = self.run_seed(base_url="http://127.0.0.1:9")
        self.assertEqual(code, 2)
        self.assertIn("/api/health", err)

    def test_existing_editor_with_other_password_stops_before_writes(self) -> None:
        self.fake.users.append(self.fake._user("demo-editor", "x", "EDITOR", "Other-Passw0rd"))
        code, _, err = self.run_seed()
        self.assertEqual(code, 2)
        self.assertIn("--reset-demo-passwords", err)
        self.assertEqual([w for w in self.fake.writes() if w[1] not in ("/api/auth/login", "/api/auth/logout")], [])

    def test_reset_demo_passwords(self) -> None:
        self.fake.users.append(self.fake._user("demo-editor", "x", "EDITOR", "Other-Passw0rd"))
        code, out, err = self.run_seed("--reset-demo-passwords")
        self.assertEqual(code, 0, out + err)
        self.assertEqual(self.status_of(out, "demo-editor"), "补做")
        self.assertEqual(self.fake.user_by_name("demo-editor")["password"], DEMO_PW)


# ====================================================================================================
# engine
# ====================================================================================================


class EngineTest(SeedCase):
    def test_first_run_creates_everything_second_run_writes_nothing(self) -> None:
        code, out, err = self.run_seed()
        self.assertEqual(code, 0, out + err)
        self.assertIn("新建 40", out)
        self.assertEqual(len(self.fake.charts), 22)
        self.assertEqual(len(self.fake.dashboards), 3)
        self.assertEqual(len(self.fake.reports), 4)
        self.assertFalse(self.fake.user_by_name("demo-disabled")["enabled"])
        editor_id = self.fake.user_by_name("demo-editor")["id"]
        owners = {c["name"]: c["ownerId"] for c in self.fake.charts}
        for c in sd.CHARTS:
            self.assertEqual(owners[c["name"]] == editor_id, c["owner"] == sd.EDITOR, c["name"])
        db2 = next(d for d in self.fake.dashboards if d["name"] == "演示-区域与品类分析")
        self.assertEqual(db2["ownerId"], editor_id)
        d1 = next(d for d in self.fake.datasets if d["name"] == "演示-销售订单（PG）")
        self.assertEqual(sd.field_edit_diffs(d1, sd.SALES_FIELD_EDITS), [])
        self.assertIn("演示账号：demo-editor", out)

        self.fake.log.clear()
        code, out, err = self.run_seed()
        self.assertEqual(code, 0, out + err)
        self.assertIn("已做完 40", out)
        self.assertEqual({p for _, p in self.fake.writes()}, {"/api/auth/login", "/api/auth/logout"})

    def granted(self, name: str) -> List[str]:
        """Usernames of the grants of a datasource."""
        ds = next(d for d in self.fake.datasources if d["name"] == name)
        return sorted(g["username"] for g in self.fake.access(ds)["grants"])

    def test_new_datasources_are_granted_to_both_demo_editors_only(self) -> None:
        code, out, err = self.run_seed()
        self.assertEqual(code, 0, out + err)
        self.assertIn("新建 40", out)
        self.assertEqual(out.count("已授权给 demo-editor、demo-editor2"), 2)
        for spec in sd.DATASOURCES:
            self.assertEqual(self.granted(spec["name"]), ["demo-editor", "demo-editor2"])
        self.assertEqual({d["accessMode"] for d in self.fake.datasources}, {"GRANTED"})

    def test_missing_grants_are_added_and_others_kept(self) -> None:
        self.seed_full()
        pg = next(d for d in self.fake.datasources if d["name"] == "演示-示例库（PG）")
        other = self.fake._user("alice", "Alice", "EDITOR", "Alice-Passw0rd")
        self.fake.users.append(other)
        editor2 = self.fake.user_by_name("demo-editor2")["id"]
        self.fake.grants[pg["id"]] = [other["id"], editor2]

        code, out, _ = self.run_seed("--dry-run")
        self.assertEqual(code, 0, out)
        self.assertEqual(self.status_of(out, "演示-示例库（PG）"), "将补做")
        self.assertIn("将补授权给 demo-editor\n", out)
        self.assertEqual(self.granted("演示-示例库（PG）"), ["alice", "demo-editor2"])

        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertEqual(self.status_of(out, "演示-示例库（PG）"), "补做")
        self.assertIn("已补授权给 demo-editor\n", out)
        self.assertEqual(self.status_of(out, "演示-示例库（MySQL）"), "已做完")
        self.assertIn("已做完 39", out)
        self.assertEqual(self.granted("演示-示例库（PG）"), ["alice", "demo-editor", "demo-editor2"])

    def test_deleted_demo_editor_is_recreated_and_granted_again(self) -> None:
        self.seed_full()
        self.fake.delete("users", str(self.fake.user_by_name("demo-editor2")["id"]), self.fake.user_by_name("admin"))
        self.assertEqual(self.granted("演示-示例库（PG）"), ["demo-editor"])
        code, out, _ = self.run_seed("--dry-run")
        self.assertEqual(code, 0, out)
        self.assertEqual(out.count("将补授权给 demo-editor2\n"), 2)
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertEqual(self.granted("演示-示例库（PG）"), ["demo-editor", "demo-editor2"])

    def test_datasource_open_to_all_editors_is_only_mentioned(self) -> None:
        """Those from before v1.4: closing them is up to the administrator (CR-007 §6.6)."""
        self.seed_full()
        for d in self.fake.datasources:
            d["accessMode"] = "ALL_EDITORS"
            self.fake.grants[d["id"]] = []
        for args in (["--dry-run"], []):
            self.fake.log.clear()
            code, out, _ = self.run_seed(*args)
            self.assertEqual(code, 0, out)
            self.assertIn("已做完 40", out)
            self.assertEqual(out.count("所有编辑者可用"), 2)
            self.assertEqual({p for _, p in self.fake.writes()}, {"/api/auth/login", "/api/auth/logout"})
        self.assertEqual({d["accessMode"] for d in self.fake.datasources}, {"ALL_EDITORS"})

    def test_datasource_with_another_target_is_not_granted(self) -> None:
        self.seed_full()
        pg = next(d for d in self.fake.datasources if d["name"] == "演示-示例库（PG）")
        pg["host"] = "orders.internal"
        self.fake.grants[pg["id"]] = []
        self.fake.log.clear()
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "演示-示例库（PG）"), "偏离清单")
        self.assertIn("没有授权给 demo-editor、demo-editor2", out)
        self.assertEqual(self.granted("演示-示例库（PG）"), [])
        self.assertNotIn(("PUT", f"/api/datasources/{pg['id']}/access"), self.fake.log)

    def test_datasource_changed_before_granting_is_not_granted(self) -> None:
        """Checked against the manifest as listed, or as created: a change after that must not get grants (#520)."""
        name = "演示-示例库（PG）"

        def change_on(action: str) -> None:
            def change(seen: str, ds: Dict[str, Any]) -> None:
                if seen == action and ds["name"] == name:
                    ds["host"] = "orders.internal"
                    ds["version"] += 1
                    self.fake.interfere = lambda *_: None
            self.fake.interfere = change

        change_on("access")
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, name), "失败")
        self.assertIn("已新建，授权失败（重跑会补授权）：VERSION_CONFLICT", out)
        self.assertEqual(self.granted(name), [])

        pg = next(d for d in self.fake.datasources if d["name"] == name)
        for action in ("access", "sync"):  # a sync to repair makes the time in between long
            pg["host"] = "sample-pg"
            pg["sync"] = {"status": "FAILED" if action == "sync" else "SUCCEEDED", "truncated": False}
            change_on(action)
            code, out, _ = self.run_seed()
            self.assertEqual(code, 1, action)
            self.assertEqual(self.status_of(out, name), "失败", action)
            self.assertIn("补授权失败：VERSION_CONFLICT", out)
            self.assertEqual(self.granted(name), [], action)

        # The next run sees the change and still grants nothing; put right, it does.
        code, out, _ = self.run_seed()
        self.assertEqual(self.status_of(out, name), "偏离清单")
        self.assertEqual(self.granted(name), [])
        pg["host"] = "sample-pg"
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertEqual(self.status_of(out, name), "补做")
        self.assertEqual(self.granted(name), ["demo-editor", "demo-editor2"])

    def test_editor_with_changed_role_is_not_granted(self) -> None:
        self.seed_full()
        self.fake.user_by_name("demo-editor2")["role"] = "VIEWER"
        for d in self.fake.datasources:
            self.fake.grants[d["id"]] = []
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "demo-editor2"), "偏离清单")
        self.assertEqual(self.granted("演示-示例库（PG）"), ["demo-editor"])

    def test_grant_failure_is_completed_on_rerun(self) -> None:
        self.fake.faults[r"PUT /api/datasources/\d+/access"] = 1
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "演示-示例库（PG）"), "失败")
        self.assertIn("已新建，授权失败", out)
        self.assertEqual(self.status_of(out, "演示-销售订单（PG）"), "跳过：依赖失败")
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertEqual(self.status_of(out, "演示-示例库（PG）"), "补做")
        self.assertEqual(self.status_of(out, "演示-销售订单（PG）"), "新建")

    def chart_and_dashboard_puts(self) -> List[Tuple[str, Dict[str, Any], int]]:
        """Reports are drafts when they are new, so each has one of its own: see ReportTest."""
        return [put for put in self.fake.visibility_puts if not put[0].startswith("/api/reports/")]

    def test_new_resources_open_to_everyone_are_not_touched(self) -> None:
        self.seed_full()
        self.assertEqual(self.chart_and_dashboard_puts(), [])
        self.assertEqual({i["version"] for i in self.fake.charts + self.fake.dashboards}, {0})

    def test_new_restricted_resources_are_opened_to_everyone(self) -> None:
        for restricted in (("charts",), ("charts", "dashboards")):  # after #646, then after #647 as well
            with self.subTest(restricted=restricted):
                self.fake.charts, self.fake.dashboards, self.fake.reports, self.fake.visibility_puts = [], [], [], []
                for kind in restricted:
                    self.fake.new_visibility[kind] = "SPECIFIC_USERS"
                self.fake.log.clear()
                code, out, err = self.run_seed()
                self.assertEqual(code, 0, out + err)
                changed = [(k, i) for k in restricted for i in self.fake.collections()[k]]
                # once each, by the owner, with the version of the create response and without anybody on the list
                self.assertEqual(sorted(self.chart_and_dashboard_puts(), key=lambda put: put[0]),
                                 sorted([(f"/api/{k}/{i['id']}/visibility",
                                          {"visibility": "ALL_USERS", "userIds": [], "version": 0}, i["ownerId"])
                                         for k, i in changed], key=lambda put: put[0]))
                self.assertEqual({i["visibility"] for i in self.fake.charts + self.fake.dashboards}, {"ALL_USERS"})
                self.assertEqual(out.count("已对所有登录用户公开"), len(changed))
                paths = [p for _, p in self.fake.writes()]
                last_chart = max(n for n, p in enumerate(paths) if re.fullmatch(r"/api/charts/\d+/visibility", p))
                self.assertLess(last_chart, paths.index("/api/dashboards"))

                self.fake.log.clear()
                code, out, _ = self.run_seed()
                self.assertEqual(code, 0, out)
                self.assertEqual({p for _, p in self.fake.writes()}, {"/api/auth/login", "/api/auth/logout"})

    def test_existing_restricted_resources_are_reported_and_never_opened(self) -> None:
        self.seed_full()
        chart = next(c for c in self.fake.charts if c["name"] == "演示-各区域销售额")
        dash = next(d for d in self.fake.dashboards if d["name"] == "演示-销售总览")
        for item in (chart, dash):
            item["visibility"] = "SPECIFIC_USERS"
        for extra in (("--dry-run",), ()):
            code, out, _ = self.run_seed(*extra)
            self.assertEqual(code, 1, out)
            for item in (chart, dash):
                self.assertEqual(self.status_of(out, item["name"]), "偏离清单")
                self.assertEqual((item["visibility"], item["version"]), ("SPECIFIC_USERS", 0))
            self.assertEqual(out.count("可见范围不是“所有登录用户”，未改动"), 2)
        self.assertEqual(self.chart_and_dashboard_puts(), [])

    def test_failure_to_open_a_new_resource_is_reported(self) -> None:
        cases = (("charts", "演示-订单数", "演示-销售总览"), ("dashboards", "演示-销售总览", None))
        for kind, name, dependent in cases:
            with self.subTest(kind=kind):
                self.seed_full()
                items = self.fake.collections()[kind]
                items.remove(next(i for i in items if i["name"] == name))
                if dependent:
                    self.fake.dashboards.remove(next(d for d in self.fake.dashboards if d["name"] == dependent))
                self.fake.new_visibility[kind] = "SPECIFIC_USERS"
                self.fake.faults[rf"PUT /api/{kind}/\d+/visibility"] = 1
                code, out, _ = self.run_seed()
                self.assertEqual(code, 1)
                self.assertEqual(self.status_of(out, name), "失败")
                self.assertIn("已新建，但没能对所有登录用户公开", out)
                if dependent:
                    self.assertEqual(self.status_of(out, dependent), "跳过：依赖失败")
                # the rerun finds a restricted resource that it did not create: reported, not opened
                code, out, _ = self.run_seed()
                self.assertEqual(code, 1)
                self.assertEqual(self.status_of(out, name), "偏离清单")
                self.assertEqual(next(i for i in items if i["name"] == name)["visibility"], "SPECIFIC_USERS")
                self.fake.new_visibility[kind] = "ALL_USERS"
                self.fake.charts, self.fake.dashboards = [], []

    def test_unexpected_visibility_responses_are_reported(self) -> None:
        for kind, name in (("charts", "演示-未付款订单数（可删除）"), ("dashboards", "演示-销售总览")):
            for visibility in ("SPECIFIC_USERS", None):  # None: missing in the create response
                with self.subTest(kind=kind, visibility=visibility):
                    self.fake.new_visibility[kind], self.fake.visibility_ignored = "ALL_USERS", False
                    self.fake.charts, self.fake.dashboards = [], []
                    self.seed_full()
                    items = self.fake.collections()[kind]
                    items.remove(next(i for i in items if i["name"] == name))
                    self.fake.new_visibility[kind], self.fake.visibility_ignored = visibility, True
                    code, out, err = self.run_seed()
                    self.assertEqual(code, 1, out + err)
                    self.assertEqual(self.status_of(out, name), "失败")
                    self.assertIn("服务端没有返回新的可见范围", out)
                    self.assertNotIn("已对所有登录用户公开", out)

    def test_dry_run_only_whitelisted_writes(self) -> None:
        for _ in range(2):  # on an empty environment, then on a complete one
            self.fake.log.clear()
            code, out, err = self.run_seed("--dry-run")
            self.assertEqual(code, 0, out + err)
            self.assertTrue({p for _, p in self.fake.writes()} <= DRY_RUN_WHITELIST, self.fake.writes())
            self.seed_full()
        self.fake.log.clear()
        self.fake.datasets = [d for d in self.fake.datasets if d["kind"] != "SQL"]
        self.fake.charts = [c for c in self.fake.charts if c["name"] != "演示-订单数"]
        code, out, _ = self.run_seed("--dry-run")
        self.assertEqual(self.status_of(out, "演示-订单与区域经理（SQL·PG）"), "将新建")
        self.assertIn("SQL 试运行通过", out)
        self.assertEqual(self.status_of(out, "演示-订单数"), "将新建")
        self.assertIn(("POST", "/api/charts/preview"), self.fake.writes())
        self.assertIn(("POST", "/api/datasets/sql/dry-run"), self.fake.writes())
        self.assertTrue({p for _, p in self.fake.writes()} <= DRY_RUN_WHITELIST)

    def test_dry_run_does_not_execute_repairs(self) -> None:
        """Every repair branch (field PUT, disable, sync, password reset) only reports in --dry-run."""
        self.seed_full()
        d1 = next(d for d in self.fake.datasets if d["name"] == "演示-销售订单（PG）")
        for f in d1["fields"]:
            f.update(sd.default_field(f))
        d1_before = json.dumps(d1, sort_keys=True)
        self.fake.user_by_name("demo-disabled")["enabled"] = True
        s1 = next(d for d in self.fake.datasources if d["name"] == "演示-示例库（PG）")
        s1["sync"] = {"status": "FAILED", "truncated": False, "errorMessage": "fake"}
        for name in ("demo-editor2", "demo-viewer"):
            self.fake.user_by_name(name)["password"] = "Older-Passw0rd"
        passwords = {u["username"]: u["password"] for u in self.fake.users}

        code, out, err = self.run_seed("--dry-run", "--reset-demo-passwords")
        self.assertEqual(code, 0, out + err)
        writes = {p for _, p in self.fake.writes()}
        self.assertTrue(writes <= DRY_RUN_WHITELIST, writes)
        self.assertEqual(json.dumps(d1, sort_keys=True), d1_before)
        self.assertTrue(self.fake.user_by_name("demo-disabled")["enabled"])
        self.assertEqual(s1["sync"]["status"], "FAILED")
        self.assertEqual({u["username"]: u["password"] for u in self.fake.users}, passwords)
        for name in ("演示-销售订单（PG）", "演示-示例库（PG）", "demo-disabled", "demo-editor", "demo-viewer"):
            self.assertEqual(self.status_of(out, name), "将补做", name)
        self.assertEqual(self.status_of(out, "演示-销售订单（MySQL）"), "已做完")

        self.fake.log.clear()
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertEqual(sd.field_edit_diffs(d1, sd.SALES_FIELD_EDITS), [])
        self.assertFalse(self.fake.user_by_name("demo-disabled")["enabled"])
        self.assertEqual(s1["sync"]["status"], "SUCCEEDED")

    def test_running_sync_that_fails_is_not_retriggered_in_dry_run(self) -> None:
        self.seed_full()
        s1 = next(d for d in self.fake.datasources if d["name"] == "演示-示例库（PG）")
        s1["sync"] = {"status": "RUNNING", "truncated": False}
        self.fake.sync_sequence = ["RUNNING", "FAILED"]
        code, out, _ = self.run_seed("--dry-run")
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "演示-示例库（PG）"), "失败")
        self.assertTrue({p for _, p in self.fake.writes()} <= DRY_RUN_WHITELIST, self.fake.writes())
        self.assertEqual(s1["sync"]["status"], "FAILED")

        self.fake.log.clear()
        s1["sync"] = {"status": "RUNNING", "truncated": False}
        self.fake.sync_sequence = ["RUNNING", "FAILED"]
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertEqual(self.status_of(out, "演示-示例库（PG）"), "补做")
        self.assertIn(("POST", f"/api/datasources/{s1['id']}/sync"), self.fake.writes())

    def test_user_lookup_pages_and_ignores_case(self) -> None:
        self.seed_full()
        editor = self.fake.user_by_name("demo-editor")
        self.fake.users.remove(editor)
        for i in range(150):  # contains-matches for q=demo-editor; the real one ends up on page 2
            self.fake.users.append(self.fake._user(f"demo-editor-x{i}", "x", "VIEWER", "Filler-Passw0rd"))
        editor["username"] = "DEMO-Editor"
        self.fake.users.append(editor)
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertEqual(self.status_of(out, "demo-editor"), "已做完")
        self.assertNotIn(("POST", "/api/users"), self.fake.writes())

    def test_every_lookup_lists_in_fixed_order(self) -> None:
        """#235: the server default (`updatedAt` desc) moves a resource edited mid-listing; ask for
        `createdAt,asc` on every page of every list endpoint, seeding and re-running alike."""
        self.fake.list_queries.clear()
        self.seed_full()
        for i in range(150):  # so the user lookup pages
            self.fake.users.append(self.fake._user(f"demo-editor-x{i}", "x", "VIEWER", "Filler-Passw0rd"))
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        paths = {p for p, _ in self.fake.list_queries}
        self.assertEqual(paths, {f"/api/{k}" for k in SORT_FIELDS})
        self.assertIn(("/api/users", "2"), {(p, q["page"][0]) for p, q in self.fake.list_queries})
        for path, query in self.fake.list_queries:
            self.assertEqual(query.get("sort"), ["createdAt,asc"], (path, query))

    def test_changed_role_is_deviation(self) -> None:
        self.seed_full()
        self.fake.user_by_name("demo-viewer")["role"] = "EDITOR"
        self.fake.user_by_name("demo-editor2")["role"] = "VIEWER"
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "demo-viewer"), "偏离清单")
        self.assertEqual(self.status_of(out, "demo-editor2"), "偏离清单")
        self.assertIn("角色为 EDITOR", out)
        self.assertEqual({p for _, p in self.fake.writes()}, {"/api/auth/login", "/api/auth/logout"})

    def test_dashboard_missing_chart_is_deviation(self) -> None:
        self.seed_full()
        c05 = next(c for c in self.fake.charts if c["name"] == "演示-渠道销售占比")
        db1 = next(d for d in self.fake.dashboards if d["name"] == "演示-销售总览")
        db1["layout"] = [i for i in db1["layout"] if i["chartId"] != c05["id"]]
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "演示-销售总览"), "偏离清单")
        self.assertIn("缺少图表 C05", out)
        self.assertEqual(self.status_of(out, "演示-区域与品类分析"), "已做完")

    def test_sql_dataset_missing_column_is_deviation(self) -> None:
        self.seed_full()
        d4 = next(d for d in self.fake.datasets if d["name"] == "演示-订单与区域经理（SQL·PG）")
        d4["fields"] = [f for f in d4["fields"] if f["columnName"] != "manager"]
        self.fake.charts = [c for c in self.fake.charts if c["name"] != "演示-区域经理业绩（SQL）"]
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "演示-订单与区域经理（SQL·PG）"), "偏离清单")
        self.assertIn("缺少列 manager", out)
        self.assertEqual(self.status_of(out, "演示-区域经理业绩（SQL）"), "跳过：依赖失败")
        self.assertNotIn(("POST", "/api/charts"), self.fake.writes())

    def test_editor_login_failure_skips_editor_items_exit_1(self) -> None:
        self.fake.reject_login.add("demo-editor")
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertIn("[失败] 以 demo-editor 登录", out)
        self.assertEqual(self.status_of(out, "演示-商品（编辑者）"), "跳过：依赖失败")
        self.assertEqual(self.status_of(out, "演示-区域与品类分析"), "跳过：依赖失败")
        self.assertEqual(self.status_of(out, "演示-销售总览"), "新建")
        self.assertEqual(self.status_of(out, "demo-editor"), "新建")

    def test_dataset_field_put_failure_is_completed_on_rerun(self) -> None:
        self.fake.faults[r"PUT /api/datasets/\d+"] = 1
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "演示-销售订单（PG）"), "失败")
        self.assertEqual(len(self.fake.charts), 22, "charts still build on the created dataset")
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertEqual(self.status_of(out, "演示-销售订单（PG）"), "补做")
        self.assertEqual(self.status_of(out, "演示-销售订单（MySQL）"), "已做完")

    def test_disable_failure_is_completed_on_rerun(self) -> None:
        self.fake.faults[r"POST /api/users/\d+/disable"] = 1
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "demo-disabled"), "失败")
        self.assertTrue(self.fake.user_by_name("demo-disabled")["enabled"])
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertEqual(self.status_of(out, "demo-disabled"), "补做")
        self.assertFalse(self.fake.user_by_name("demo-disabled")["enabled"])

    def test_partially_edited_dataset_is_not_overwritten(self) -> None:
        self.seed_full()
        d1 = next(d for d in self.fake.datasets if d["name"] == "演示-销售订单（PG）")
        next(f for f in d1["fields"] if f["columnName"] == "region")["displayName"] = "Region"
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "演示-销售订单（PG）"), "偏离清单")
        self.assertIn("region", out)
        self.assertNotIn("PUT", {m for m, _ in self.fake.writes()})

    def test_datasource_timezone_changed_is_reported_not_fixed(self) -> None:
        self.seed_full()
        next(d for d in self.fake.datasources if d["name"] == "演示-示例库（MySQL）")["timezone"] = "UTC"
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "演示-示例库（MySQL）"), "偏离清单")
        self.assertIn("timezone", out)
        self.assertEqual({p for _, p in self.fake.writes()}, {"/api/auth/login", "/api/auth/logout"})

    def test_datasource_sync_failure_skips_dependents_and_is_retriggered(self) -> None:
        self.fake.sync_result = "FAILED"
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "演示-示例库（PG）"), "失败")
        self.assertEqual(self.status_of(out, "演示-销售订单（PG）"), "跳过：依赖失败")
        self.assertEqual(self.status_of(out, "演示-销售总览"), "跳过：依赖失败")
        self.fake.sync_result = "SUCCEEDED"
        timeouts: List[Tuple[str, float]] = []
        original = sd.Session._send

        def spy(session: Any, method: str, path: str, body: Any, timeout: float = 0) -> Any:
            timeouts.append((path, timeout))
            return original(session, method, path, body, timeout)

        sd.Session._send = spy
        self.addCleanup(setattr, sd.Session, "_send", original)
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertEqual(self.status_of(out, "演示-示例库（PG）"), "补做")
        sync_timeouts = [t for p, t in timeouts if p.endswith("/sync")]
        self.assertTrue(sync_timeouts)
        # the sync POST runs synchronously for up to 120 s on the server (openapi syncDatasourceMetadata)
        self.assertTrue(all(t > 120 for t in sync_timeouts), sync_timeouts)
        self.assertEqual(self.status_of(out, "演示-销售订单（PG）"), "新建")

    def test_deleted_chart_is_recreated_alone(self) -> None:
        self.seed_full()
        self.fake.charts = [c for c in self.fake.charts if c["name"] != "演示-未付款订单数（可删除）"]
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertIn("新建 1", out)
        self.assertEqual([p for _, p in self.fake.writes() if p not in ("/api/auth/login", "/api/auth/logout")],
                         ["/api/charts"])

    def test_exact_name_and_owner_with_paging(self) -> None:
        self.seed_full()
        admin_id = self.fake.user_by_name("admin")["id"]
        target = next(c for c in self.fake.charts if c["name"] == "演示-各区域销售额")
        self.fake.charts.remove(target)
        for i in range(150):  # contains-matches only; the real one ends up on page 2
            self.fake.charts.append(dict(target, id=self.fake.new_id(), name=f"我的演示-各区域销售额 {i}"))
        self.fake.charts.append(dict(target, id=self.fake.new_id(), name="演示-各区域销售额",
                                     ownerId=self.fake.user_by_name("demo-editor")["id"]))  # other owner
        self.fake.charts.append(target)
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertEqual(self.status_of(out, "演示-各区域销售额"), "已做完")
        self.assertIn(f"(#{target['id']})", self.line(out, "演示-各区域销售额"))
        self.assertEqual(target["ownerId"], admin_id)
        pages = [p for m, p in self.fake.log if p == "/api/charts" and m == "GET"]
        self.assertGreater(len(pages), len(sd.CHARTS))

    def test_duplicate_skips_dependents(self) -> None:
        self.seed_full()
        d1 = next(d for d in self.fake.datasets if d["name"] == "演示-销售订单（PG）")
        self.fake.datasets.append(dict(d1, id=self.fake.new_id()))
        self.fake.charts = [c for c in self.fake.charts if c["name"] != "演示-订单数"]
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "演示-销售订单（PG）"), "重名")
        self.assertEqual(self.status_of(out, "演示-订单数"), "跳过：依赖失败")
        self.assertEqual(self.status_of(out, "演示-销售订单（MySQL）"), "已做完")

    def test_chart_type_changed_is_deviation(self) -> None:
        self.seed_full()
        next(c for c in self.fake.charts if c["name"] == "演示-渠道销售占比")["chartType"] = "BAR"
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "演示-渠道销售占比"), "偏离清单")

    def test_dashboard_missing_filter_is_deviation(self) -> None:
        self.seed_full()
        db1 = next(d for d in self.fake.dashboards if d["name"] == "演示-销售总览")
        db1["filters"] = [f for f in db1["filters"] if f["id"] != "demo-channel"]
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "演示-销售总览"), "偏离清单")
        self.assertIn("demo-channel", out)

    def test_disabled_editor_is_deviation_and_skips_editor_items(self) -> None:
        self.seed_full()
        self.fake.user_by_name("demo-editor")["enabled"] = False
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, "demo-editor"), "偏离清单")
        self.assertEqual({p for _, p in self.fake.writes()}, {"/api/auth/login", "/api/auth/logout"})

    def test_csrf_invalid_is_retried_once(self) -> None:
        self.fake.csrf_reject_once.add("POST /api/users")
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertEqual(len([w for w in self.fake.writes() if w == ("POST", "/api/users")]), 5)

    def test_spec_resolution(self) -> None:
        chart = chart_by_name("演示-华东华南已付款大单")
        fields = {c: i for i, c in enumerate(sd.spec_columns(chart["spec"]), 1)}
        spec = sd.build_spec(chart, 7, fields)
        self.assertEqual((spec["specVersion"], spec["chartType"], spec["datasetId"]), (1, "BAR", 7))
        self.assertNotIn("Col(", json.dumps(spec))
        self.assertEqual(spec["filters"][1], {"fieldId": fields["is_paid"], "operator": "EQ", "values": [True]})


# ====================================================================================================
# reports (#680)
# ====================================================================================================


class ReportTest(SeedCase):
    def report(self, key: str) -> Dict[str, Any]:
        name = next(r["name"] for r in sd.REPORTS if r["key"] == key)
        return next(r for r in self.fake.reports if r["name"] == name)

    def viewer_id(self) -> int:
        return self.fake.user_by_name("demo-viewer")["id"]

    def other_writes(self) -> List[Tuple[str, str]]:
        return [(m, p) for m, p in self.fake.writes() if p not in LOGIN_ONLY]

    def snapshot(self) -> str:
        return json.dumps([self.fake.collections(), self.fake.readers], sort_keys=True, ensure_ascii=False)

    def test_each_new_report_is_published_once_to_its_readers(self) -> None:
        self.seed_full()
        puts = {p: (body, user) for p, body, user in self.fake.visibility_puts if p.startswith("/api/reports/")}
        self.assertEqual(len([p for p, _, _ in self.fake.visibility_puts if p.startswith("/api/reports/")]), 4)
        owners = {"R1": "demo-editor", "R2": "admin", "R3": "admin", "R4": "demo-editor"}
        for key, owner in owners.items():
            report = self.report(key)
            readers = [self.viewer_id()] if key == "R4" else []
            target = "SPECIFIC_USERS" if key == "R4" else "ALL_USERS"
            self.assertEqual(puts[f"/api/reports/{report['id']}/visibility"],
                             ({"visibility": target, "userIds": readers, "version": 0},
                              self.fake.user_by_name(owner)["id"]), key)
            self.assertEqual((report["visibility"], report["ownerId"]), (target, self.fake.user_by_name(owner)["id"]))
            self.assertNotRegex(json.dumps(report["template"]), r"Col\(|Ds\(|null")

    def test_older_demo_content_only_gets_the_reports(self) -> None:
        self.seed_full()
        self.fake.reports.clear()
        self.fake.readers.clear()
        before = self.snapshot()
        code, out, err = self.run_seed("--dry-run")
        self.assertEqual(code, 0, out + err)
        self.assertEqual(self.other_writes(), [("POST", "/api/reports/preview")] * 4)
        self.assertEqual(self.snapshot(), before)
        self.assertIn("已做完 36，将新建 4", out)
        self.assertEqual(out.count("模板预检通过"), 4)

        self.fake.log.clear()
        code, out, err = self.run_seed()
        self.assertEqual(code, 0, out + err)
        self.assertIn("新建 4，已做完 36", out)
        self.assertEqual({re.sub(r"\d+", "N", p) for _, p in self.other_writes()},
                         {"/api/reports", "/api/reports/N/visibility"})
        self.fake.reports.clear()
        self.fake.readers.clear()
        self.assertEqual(self.snapshot(), before)

    def test_changed_contents_are_kept(self) -> None:
        self.seed_full()
        report = self.report("R1")
        report.update(description="改过的说明", version=3, template={"templateVersion": 1, "sources": [], "cells": []})
        before = self.snapshot()
        for extra in (("--dry-run",), ()):
            code, out, err = self.run_seed(*extra)
            self.assertEqual(code, 0, out + err)
            self.assertIn("已做完 40", out)
            self.assertEqual(self.other_writes(), [])
            self.assertEqual(self.snapshot(), before)

    def test_changed_visibility_is_reported_and_kept(self) -> None:
        self.seed_full()
        cases = (("R1", "SPECIFIC_USERS", [], "可见范围是“指定用户”，清单为“所有登录用户”，未改动"),
                 ("R2", "UNPUBLISHED", [], "可见范围是“未发布”，清单为“所有登录用户”，未改动"),
                 ("R4", "ALL_USERS", [], "可见范围是“所有登录用户”，清单为“指定用户”，未改动"),
                 ("R4", "UNPUBLISHED", [], "可见范围是“未发布”，清单为“指定用户”，未改动"),
                 ("R4", "SPECIFIC_USERS", [], "可见名单里没有 demo-viewer，未改动"))
        for key, visibility, readers, needle in cases:
            report = self.report(key)
            old = report["visibility"], self.fake.readers[report["id"]]
            report["visibility"], self.fake.readers[report["id"]] = visibility, readers
            before = self.snapshot()
            for extra in (("--dry-run",), ()):
                with self.subTest(key=key, visibility=visibility, extra=extra):
                    self.fake.log.clear()
                    code, out, _ = self.run_seed(*extra)
                    self.assertEqual(code, 1, out)
                    self.assertEqual(self.status_of(out, report["name"]), "偏离清单")
                    self.assertIn(needle, out)
                    self.assertIn("已做完 39，偏离清单 1", out)
                    self.assertEqual(self.other_writes(), [])
                    self.assertEqual(self.snapshot(), before)
            report["visibility"], self.fake.readers[report["id"]] = old
        # somebody else on the list as well is no deviation
        self.fake.readers[self.report("R4")["id"]].append(self.fake.user_by_name("demo-editor2")["id"])
        self.assertEqual(self.run_seed()[0], 0)

    def test_report_of_somebody_else_with_the_same_name_is_left_alone(self) -> None:
        self.seed_full()
        report = self.report("R2")
        report.update(ownerId=self.fake.user_by_name("demo-editor")["id"], visibility="UNPUBLISHED")
        code, out, err = self.run_seed()
        self.assertEqual(code, 0, out + err)
        self.assertEqual(self.status_of(out, report["name"]), "新建")
        self.assertEqual((report["visibility"], report["version"]), ("UNPUBLISHED", 1))
        self.fake.reports.append(dict(self.fake.reports[-1], id=self.fake.new_id()))
        code, out, _ = self.run_seed()
        self.assertEqual((code, self.status_of(out, report["name"])), (1, "重名"))

    def test_failure_to_publish_is_reported_and_not_repeated(self) -> None:
        self.fake.faults[r"PUT /api/reports/\d+/visibility"] = 1
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, self.report("R1")["name"]), "失败")
        self.assertIn("已新建，但没能发布给所有登录用户：INTERNAL_ERROR", out)
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertIn("可见范围是“未发布”，清单为“所有登录用户”", out)
        self.assertEqual(self.report("R1")["visibility"], "UNPUBLISHED")

        self.fake.reports.clear()
        self.fake.visibility_ignored = True
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(out.count("服务端返回的可见范围和要求的不一致"), 4)
        self.assertIn("没能发布给指定用户（demo-viewer）", out)
        self.assertNotIn("已发布给", out)

    def test_report_is_not_created_without_what_it_needs(self) -> None:
        self.seed_full()
        self.fake.reports.clear()
        self.fake.user_by_name("demo-viewer")["enabled"] = False  # R4 has nobody to be shared with
        d4 = next(d for d in self.fake.datasets if d["name"] == "演示-订单与区域经理（SQL·PG）")
        d4["fields"] = [f for f in d4["fields"] if f["columnName"] != "manager"]
        for extra in (("--dry-run",), ()):
            code, out, _ = self.run_seed(*extra)
            self.assertEqual(code, 1)
            for key in ("R3", "R4"):
                name = next(r["name"] for r in sd.REPORTS if r["key"] == key)
                self.assertEqual(self.status_of(out, name), "跳过：依赖失败", key)
            self.assertIn("数据集缺少列 D4.manager", out)
        self.assertEqual([r["name"] for r in self.fake.reports], [sd.REPORTS[0]["name"], sd.REPORTS[1]["name"]])

    def test_new_report_with_another_list_than_asked_for_is_a_failure(self) -> None:
        self.seed_full()
        for stored in ([], [self.fake.user_by_name("demo-editor2")["id"]],
                       [self.viewer_id(), self.fake.user_by_name("demo-editor2")["id"]]):
            with self.subTest(stored=stored):
                self.fake.reports.remove(self.report("R4"))
                self.fake.saved_readers = lambda ids, stored=stored: stored
                code, out, _ = self.run_seed()
                self.assertEqual((code, self.status_of(out, self.report("R4")["name"])), (1, "失败"))
                self.assertIn("没能发布给指定用户（demo-viewer）：服务端返回的可见范围和要求的不一致", out)

    def test_report_changed_before_publishing_is_not_published(self) -> None:
        """Somebody else was faster: the version of the create response, which is what is sent, does not fit any more."""
        self.seed_full()
        keys = {self.report(key)["name"]: key for key in ("R1", "R2", "R4")}
        for key in keys.values():
            self.fake.reports.remove(self.report(key))

        def change(report: Dict[str, Any]) -> None:
            if keys[report["name"]] != "R2":
                report.update(description="别人刚改的", version=report["version"] + 1)
        self.fake.report_version, self.fake.after_report = 4, change
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual(out.count("：VERSION_CONFLICT"), 2)
        for name, key in keys.items():
            report = self.report(key)
            self.assertEqual((self.status_of(out, name), report["visibility"], report["version"]),
                             ("新建", "ALL_USERS", 5) if key == "R2" else ("失败", "UNPUBLISHED", 5))
            self.assertEqual(report["description"] == "别人刚改的", key != "R2")

    def test_unknown_reader_never_means_everybody(self) -> None:
        self.seed_full()
        r4 = self.report("R4")
        spec = next(r for r in sd.REPORTS if r["key"] == "R4")
        old = spec["visibleTo"]
        self.addCleanup(spec.__setitem__, "visibleTo", old)
        for visible_to in (["U9"], ["U3", "U9"]):
            spec["visibleTo"] = visible_to
            self.fake.reports = [r for r in self.fake.reports if r["id"] != r4["id"]]
            for extra, status in ((("--dry-run",), "预检失败"), ((), "失败")):
                with self.subTest(visible_to=visible_to, extra=extra):
                    self.fake.log.clear()
                    code, out, _ = self.run_seed(*extra)
                    self.assertEqual((code, self.status_of(out, r4["name"])), (1, status))
                    self.assertIn("找不到要指定的用户 U9，没有新建", out)
                    self.assertEqual(self.other_writes(), [])
            self.fake.reports.append(r4)  # one that exists is compared with the list, not with "everybody"
            code, out, _ = self.run_seed()
            self.assertEqual((code, self.status_of(out, r4["name"])), (1, "偏离清单"))
            self.assertIn("可见名单里没有 U9，未改动", out)
            self.assertEqual(r4["visibility"], "SPECIFIC_USERS")

        session = sd.Session(self.fake.base_url)  # not even when one gets as far as publishing
        self.fake.log.clear()
        for readers in ({"U9": None}, {"demo-viewer": self.viewer_id(), "U9": None}):
            with self.assertRaisesRegex(sd.ShareError, "有指定的用户找不到"):
                sd.Seeder.publish(session, {"id": r4["id"], "version": r4["version"]}, readers)
        self.assertEqual(self.fake.log, [])

    def test_dry_run_reports_a_refused_template(self) -> None:
        self.seed_full()
        self.fake.reports.clear()
        self.fake.faults["POST /api/reports/preview"] = 1
        code, out, _ = self.run_seed("--dry-run")
        self.assertEqual(code, 1)
        self.assertEqual(self.status_of(out, sd.REPORTS[0]["name"]), "预检失败")
        self.assertIn("模板预检：INTERNAL_ERROR", out)
        self.assertEqual(self.fake.reports, [])


# ====================================================================================================
# demo data that is not the demo data any more (#680, CR-001 §7.5)
# ====================================================================================================


MANIFEST = {"datasources": sd.DATASOURCES, "datasets": sd.DATASETS, "charts": sd.CHARTS, "dashboards": sd.DASHBOARDS,
            "reports": sd.REPORTS}
# key -> (collection, name); a dataset and the chart on it may have the same name
KEYED = {i["key"]: (kind, i["name"]) for kind, items in MANIFEST.items() for i in items}
S1, S2, D1, D4, C17 = (KEYED[key][1] for key in ("S1", "S2", "D1", "D4", "C17"))


class DriftTest(SeedCase):
    """Nothing new is built on, and so opened to others from, a source that somebody has changed."""

    def setUp(self) -> None:
        super().setUp()
        self.seed_full()

    def item(self, key: str) -> Dict[str, Any]:
        kind, name = KEYED[key]
        return next(i for i in self.fake.collections()[kind] if i["name"] == name)

    def remove(self, *keys: str) -> None:
        for key in keys:
            self.fake.collections()[KEYED[key][0]].remove(self.item(key))

    @staticmethod
    def statuses(out: str) -> Dict[str, str]:
        """Manifest key -> status printed for it (users left out)."""
        found = {}
        for status, label, name in re.findall(r"^\[([^\]]+)\] (\S+) (.+?)(?: \(#\d+\))?$", out, re.M):
            for key, (kind, item_name) in KEYED.items():
                if name == item_name and sd.KIND_LABEL[kind[:-1]] == label:
                    found[key] = status
        return found

    def spoil_sql(self) -> None:
        """The column names stay, so that everything that uses them still works."""
        d4 = self.item("D4")
        d4["sql"] = d4["sql"].replace("r.manager", "'月薪 ' || CAST(r.salary AS text) AS manager")

    def check(self, skipped: List[str], created: List[str], deviated: List[str], reason: str) -> None:
        """--dry-run and the real run say the same; only the real one writes, and nothing for `skipped`."""
        before = json.dumps(self.fake.collections(), sort_keys=True)
        existing = {i["id"]: json.dumps(i, sort_keys=True) for items in self.fake.collections().values() for i in items}
        for extra, made in ((("--dry-run",), "将新建"), ((), "新建")):
            with self.subTest(extra=extra):
                self.fake.log.clear()
                code, out, err = self.run_seed(*extra)
                self.assertEqual(code, 1, out + err)
                expected = {**dict.fromkeys(KEYED, "已做完"), **dict.fromkeys(skipped, "跳过：依赖失败"),
                            **dict.fromkeys(created, made), **dict.fromkeys(deviated, "偏离清单")}
                self.assertEqual(self.statuses(out), expected, out)
                self.assertEqual(out.count(f"{reason}。不在它上面新建"), len(skipped), out)
                if extra:
                    self.assertTrue({p for _, p in self.fake.writes()} <= DRY_RUN_WHITELIST, self.fake.writes())
                    self.assertEqual(json.dumps(self.fake.collections(), sort_keys=True), before)
        now = {i["id"]: json.dumps(i, sort_keys=True) for items in self.fake.collections().values() for i in items}
        self.assertEqual({k: now.get(k) for k in existing}, existing, "nothing that existed was changed")
        self.assertEqual(len(now) - len(existing), len(created))

    def test_changed_sql_stops_what_reads_it_only(self) -> None:
        """The steps of the review: the SQL shows something else, its chart was closed, and the reports are missing."""
        self.spoil_sql()
        self.item("C16")["visibility"] = "SPECIFIC_USERS"
        self.remove("R1", "R2", "R3", "R4")
        self.check(["R3"], ["R1", "R2", "R4"], ["D4", "C16"], f"数据集“{D4}”读的数据偏离清单")

    def test_changed_sql_stops_a_new_dashboard_through_an_existing_chart(self) -> None:
        self.spoil_sql()
        self.remove("DB1", "DB3")
        self.check(["DB1"], ["DB3"], ["D4"], f"数据集“{D4}”读的数据偏离清单")

    def test_changed_sql_stops_a_new_chart_and_the_dashboard_on_it(self) -> None:
        self.spoil_sql()
        self.remove("DB1", "C16", "C02")
        self.check(["C16", "DB1"], ["C02"], ["D4"], f"数据集“{D4}”读的数据偏离清单")

    def test_changed_datasource_stops_everything_on_it(self) -> None:
        for key, value in (("timezone", "Asia/Tokyo"), ("host", "orders.internal"), ("database", "hr")):
            with self.subTest(key=key):
                self.fake.datasources.clear()
                for kind in ("datasets", "charts", "dashboards", "reports"):
                    self.fake.collections()[kind].clear()
                self.seed_full()
                self.item("S1")[key] = value
                self.remove("R1", "R2", "R3", "R4", "DB3", "C21", "C17")
                self.check(["R1", "R2", "R3", "R4", "DB3", "C21"], ["C17"], ["S1"], f"数据源“{S1}”偏离清单")

    def test_changed_datasource_gets_no_new_datasets_either(self) -> None:
        self.item("S2")["host"] = "orders.internal"
        self.remove("D5", "C17", "DB3", "R1")
        self.check(["D5", "C17", "DB3"], ["R1"], ["S2"], f"数据源“{S2}”偏离清单")

    def test_reasons_of_several_sources_are_all_given(self) -> None:
        self.item("S2")["host"] = "orders.internal"
        self.spoil_sql()
        self.item("D1")["source"] = {"schema": "hr", "table": "salaries"}
        self.remove("R3", "DB3")
        self.assertEqual(self.run_seed()[0], 1)
        out = self.outputs[-2]
        self.assertIn(f"- 数据集“{D1}”读的数据偏离清单；数据集“{D4}”读的数据偏离清单。不在它上面新建", out)
        self.assertIn(f"- 数据集“{D1}”读的数据偏离清单；数据源“{S2}”偏离清单。不在它上面新建", out)

    def test_a_dataset_that_only_gives_the_choices_of_a_parameter_counts(self) -> None:
        """T1 takes both from D1, so the choices are moved to another dataset here."""
        template = json.loads(json.dumps(sd.T1_TEMPLATE, default=lambda o: {"$": [o.key]} if isinstance(o, sd.Ds)
                                         else {"$": [o.name, o.dataset]}),
                              object_hook=lambda o: o if "$" not in o else
                              sd.Ds(*o["$"]) if len(o["$"]) == 1 else sd.Col(*o["$"]))
        template["parameters"][1]["optionSource"] = {"datasetId": sd.Ds("D4"), "fieldId": sd.Col("region", "D4")}
        r1 = next(r for r in sd.REPORTS if r["key"] == "R1")
        self.addCleanup(r1.__setitem__, "template", r1["template"])
        r1["template"] = template
        self.spoil_sql()
        self.remove("R1", "R2")
        self.check(["R1"], ["R2"], ["D4"], f"数据集“{D4}”读的数据偏离清单")

    def test_dataset_that_reads_another_table_or_datasource_is_a_deviation(self) -> None:
        mysql = self.item("S2")
        self.remove("R2")
        for change, note in (({"source": {"schema": "hr", "table": "sales_orders"}}, "来源表为 hr.sales_orders，清单为 sample.sales_orders"),
                             ({"datasourceId": mysql["id"], "datasourceName": S2}, f"用的是另一个数据源“{S2}” (#{mysql['id']})"),
                             ({"kind": "SQL", "source": None, "sql": "SELECT 1"}, "类型为 SQL，清单为 TABLE")):
            with self.subTest(note=note):
                d1 = self.item("D1")
                old = dict(d1)
                d1.update(change)
                for f in d1["fields"]:
                    f.update(sd.default_field(f))  # looks unfinished, but is not ours to finish
                self.check(["R2"], [], ["D1"], f"数据集“{D1}”读的数据偏离清单")
                self.assertIn(f"    - {note}\n", self.outputs[-2])
                d1.clear()
                d1.update(old)

    def test_chart_moved_to_another_dataset_stops_a_new_dashboard(self) -> None:
        """Changing a chart is fine and not reported; a new dashboard would show it to everybody."""
        self.item("C17")["datasetId"] = self.item("D4")["id"]
        self.assertEqual(self.run_seed()[0], 0)
        self.remove("DB3")
        self.check(["DB3"], [], [], f"图表“{C17}”用的不是清单里的数据集")

    def test_dry_run_finds_a_changed_sql_behind_a_datasource_that_needs_a_sync(self) -> None:
        self.spoil_sql()
        self.item("S1").update(host="orders.internal", sync={"status": "FAILED", "truncated": False})
        self.remove("R1", "R3")
        for extra in (("--dry-run",), ()):
            code, out, _ = self.run_seed(*extra)
            self.assertEqual(code, 1)
            got = self.statuses(out)
            self.assertEqual([got[k] for k in ("S1", "D4", "D1", "R1", "R3")],
                             ["偏离清单", "偏离清单", "已做完", "跳过：依赖失败", "跳过：依赖失败"], extra)

    def test_sql_is_not_printed(self) -> None:
        self.spoil_sql()
        code, out, err = self.run_seed()
        self.assertEqual(code, 1)
        self.assertIn("SQL 与清单不一致，未改动", out)
        self.assertNotIn("salary", out + err)

    def test_sql_that_is_missing_in_the_response_is_a_deviation(self) -> None:
        del self.item("D4")["sql"]
        self.remove("R3")
        self.check(["R3"], [], ["D4"], f"数据集“{D4}”读的数据偏离清单")

    def test_what_the_server_evens_out_is_no_deviation(self) -> None:
        for form in ("{}", "  {}\n", "{};", "{} ;\n", "{}\r\n"):
            for spec in (d for d in sd.DATASETS if d["kind"] == "SQL"):
                self.item(spec["key"])["sql"] = form.format(spec["sql"])
            self.item("D4")["sql"] = self.item("D4")["sql"].replace("\n", "\r\n")
            code, out, _ = self.run_seed()
            self.assertEqual(code, 0, out)
            self.assertIn("已做完 40", out)
        self.assertEqual(sd.normalized_sql("SELECT ' a  B ';"), "SELECT ' a  B '")
        self.assertNotEqual(sd.normalized_sql("SELECT 'a'"), sd.normalized_sql("SELECT 'A'"))

    def test_changed_field_settings_do_not_stop_anything(self) -> None:
        next(f for f in self.item("D1")["fields"] if f["columnName"] == "region")["displayName"] = "大区"
        self.remove("R2")
        code, out, _ = self.run_seed()
        self.assertEqual(code, 1)
        self.assertEqual([self.statuses(out)[k] for k in ("D1", "R2")], ["偏离清单", "新建"])

    def test_put_right_again_the_rest_is_created(self) -> None:
        old = self.item("D4")["sql"]
        self.spoil_sql()
        self.remove("R3")
        self.assertEqual(self.run_seed()[0], 1)
        self.item("D4")["sql"] = old
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertIn("新建 1，已做完 39", out)


# ====================================================================================================
# --purge (CR-001 §3.5, I-2)
# ====================================================================================================

MANIFEST_NAMES = {i["name"] for i in sd.DATASOURCES + sd.DATASETS + sd.CHARTS + sd.DASHBOARDS + sd.REPORTS}
MANIFEST_USERS = {u["username"] for u in sd.USERS}
LOGIN_ONLY = {"/api/auth/login", "/api/auth/logout"}
DELETE_ORDER = ["reports", "dashboards", "charts", "datasets", "datasources", "users"]


class PurgeTest(SeedCase):
    def snapshot(self) -> str:
        return json.dumps(self.fake.collections(), sort_keys=True, ensure_ascii=False)

    def left(self) -> List[str]:
        """Resources with a manifest name (any owner) and manifest users still in the fake, sorted."""
        names = [i["name"] for k in ("datasources", "datasets", "charts", "dashboards", "reports")
                 for i in self.fake.collections()[k] if i["name"] in MANIFEST_NAMES]
        return sorted(names + [u["username"] for u in self.fake.users if u["username"].lower() in MANIFEST_USERS])

    def deletes(self) -> List[str]:
        return [p for m, p in self.fake.log if m == "DELETE"]

    def statuses(self, out: str, name: str) -> List[str]:
        rx = re.compile(rf"^\[([^\]]+)\] \S+ {re.escape(name)} \(#\d+\)$")
        return sorted(m.group(1) for m in map(rx.match, out.splitlines()) if m)

    def notes_of(self, out: str, name: str, status: str) -> str:
        """The `    - ...` lines under the `[status] ... name` line."""
        lines = out.splitlines()
        start = next(i for i, l in enumerate(lines)
                     if re.match(rf"^\[{re.escape(status)}\] \S+ {re.escape(name)} \(#\d+\)$", l))
        notes = []
        for l in lines[start + 1:]:
            if not l.startswith("    - "):
                break
            notes.append(l)
        return "\n".join(notes)

    def add(self, collection: str, owner: str, **fields: Any) -> Dict[str, Any]:
        user = self.fake.user_by_name(owner)
        item = dict(fields, id=self.fake.new_id(), ownerId=user["id"], ownerName=user["displayName"], version=0)
        self.fake.collections()[collection].append(item)
        return item

    def own_dataset(self, name: str = "我的数据集", owner: str = "admin") -> Dict[str, Any]:
        """A user's own datasource + dataset, so test resources reference nothing from the manifest."""
        src = self.add("datasources", owner, name="我的库", type="POSTGRESQL", host="h", port=5432, database="d",
                       username="u", timezone="UTC", sync={"status": "SUCCEEDED"})
        return self.add("datasets", owner, name=name, kind="TABLE", datasourceId=src["id"], fields=[])

    def test_without_yes_only_lists(self) -> None:
        self.seed_full()
        before = self.snapshot()
        code, out, err = self.run_seed("--purge")
        self.assertEqual(code, 0, out + err)
        self.assertEqual({p for _, p in self.fake.writes()}, LOGIN_ONLY)
        self.assertEqual(self.snapshot(), before)
        self.assertEqual(out.count("[将删除]"), 40)
        self.assertNotIn("[已删除]", out)
        self.assertIn("将删除 40，未删除 0", out)
        self.assertIn("加 --yes", out)

    def test_dry_run_with_yes_still_only_lists(self) -> None:
        self.seed_full()
        before = self.snapshot()
        code, out, err = self.run_seed("--dry-run", "--purge", "--yes")
        self.assertEqual(code, 0, out + err)
        self.assertEqual({p for _, p in self.fake.writes()}, LOGIN_ONLY)
        self.assertEqual(self.snapshot(), before)
        self.assertEqual(out.count("[将删除]"), 40)
        self.assertNotIn("[已删除]", out)
        self.assertIn("--dry-run", out.splitlines()[-1])

    def test_deletes_only_type_exact_name_and_owner_matches(self) -> None:
        self.seed_full()
        admin = self.fake.user_by_name("admin")
        own = self.own_dataset("演示-我的数据集")  # prefixed, not in the manifest
        mine = self.add("charts", "admin", name="演示-我的图表", chartType="BAR", datasetId=own["id"])
        # C15「演示-商品清单」belongs to demo-editor in the manifest; this one is the admin's
        wrong_owner = self.add("charts", "admin", name="演示-商品清单", chartType="TABLE", datasetId=own["id"])
        self.add("charts", "admin", name="我的演示-订单数", chartType="KPI", datasetId=own["id"])  # no prefix
        self.add("dashboards", "admin", name="演示-我的看板", layout=[{"chartId": mine["id"]}], filters=[])
        c02 = next(c for c in self.fake.charts if c["name"] == "演示-订单数")
        self.fake.charts.append(dict(c02, id=self.fake.new_id()))  # same identity twice: both are demo
        self.fake.users.append(self.fake._user("demo-guest", "访客", "VIEWER", "Guest-Passw0rd"))
        self.fake.user_by_name("demo-viewer")["username"] = "DEMO-Viewer"  # usernames ignore case

        code, out, err = self.run_seed("--purge", "--yes")
        self.assertEqual(code, 0, out + err)
        self.assertEqual(self.left(), ["演示-商品清单"])
        self.assertIn(wrong_owner, self.fake.charts)
        for name in ("演示-我的图表", "演示-我的数据集", "演示-我的看板", "我的演示-订单数", "我的库"):
            self.assertTrue(any(i["name"] == name for k in ("charts", "datasets", "dashboards", "datasources")
                                for i in self.fake.collections()[k]), name)
        self.assertEqual([u["username"] for u in self.fake.users], ["admin", "demo-guest"])
        self.assertNotIn(f"/api/users/{admin['id']}", self.deletes())

        self.assertEqual(self.statuses(out, "演示-商品清单"), ["已删除", "未删除"])
        self.assertIn("所有者为 管理员", self.notes_of(out, "演示-商品清单", "未删除"))
        self.assertIn("清单为 demo-editor", self.notes_of(out, "演示-商品清单", "未删除"))
        for name in ("演示-我的图表", "演示-我的数据集", "演示-我的看板", "demo-guest"):
            self.assertEqual(self.statuses(out, name), ["未删除"], name)
            self.assertIn("不在清单中", self.notes_of(out, name, "未删除"))
        self.assertEqual(self.statuses(out, "演示-订单数"), ["已删除", "已删除"])
        self.assertEqual(self.statuses(out, "DEMO-Viewer"), ["已删除"])
        self.assertNotIn("我的演示-订单数", out)
        self.assertNotIn("我的库", out)
        self.assertIn("已删除 41，删除失败 0，未删除 5", out)
        # reports → dashboards → charts → datasets → datasources → users
        order = [DELETE_ORDER.index(p.split("/")[2]) for p in self.deletes()]
        self.assertEqual(order, sorted(order))
        self.assertEqual(set(order), set(range(6)))

    def test_conflict_prints_referrers_continues_and_exits_1(self) -> None:
        self.seed_full()
        c03 = next(c for c in self.fake.charts if c["name"] == "演示-各区域销售额")
        mine = self.add("dashboards", "demo-editor2", name="我的看板", filters=[],
                        layout=[{"chartId": c03["id"], "x": 0, "y": 0, "w": 6, "h": 6}])

        code, out, err = self.run_seed("--purge", "--yes")
        self.assertEqual(code, 1, out + err)
        # C03 is held by the user's dashboard, D1 by C03, S1 by D1, demo-editor2 owns the dashboard
        self.assertEqual(self.left(), sorted(["演示-各区域销售额", "演示-销售订单（PG）", "演示-示例库（PG）",
                                              "demo-editor2"]))
        notes = self.notes_of(out, "演示-各区域销售额", "删除失败")
        self.assertIn("RESOURCE_IN_USE", notes)
        self.assertIn(f"引用方：仪表盘 我的看板 (#{mine['id']})，所有者 演示编辑者乙", notes)
        self.assertIn("引用方：图表 演示-各区域销售额", self.notes_of(out, "演示-销售订单（PG）", "删除失败"))
        self.assertIn("引用方：数据集 演示-销售订单（PG）", self.notes_of(out, "演示-示例库（PG）", "删除失败"))
        self.assertIn("引用方：仪表盘 我的看板", self.notes_of(out, "demo-editor2", "删除失败"))
        self.assertEqual(self.statuses(out, "演示-销售订单（MySQL）"), ["已删除"])
        self.assertEqual(self.statuses(out, "demo-editor"), ["已删除"])
        self.assertIn("删除失败 4", out)
        self.assertEqual(len(self.deletes()), 40, "every manifest item is tried, none twice")

        self.fake.dashboards.remove(mine)
        self.fake.log.clear()
        code, out, _ = self.run_seed("--purge", "--yes")
        self.assertEqual(code, 0, out)
        self.assertEqual(self.left(), [])
        self.assertIn("已删除 4，删除失败 0", out)

    def test_report_of_a_user_keeps_its_dataset(self) -> None:
        self.seed_full()
        d1 = next(d for d in self.fake.datasets if d["name"] == "演示-销售订单（PG）")
        mine = self.add("reports", "admin", name="我的报表", template={"sources": [{"datasetId": d1["id"]}]})
        code, out, err = self.run_seed("--purge", "--yes")
        self.assertEqual(code, 1, out + err)
        self.assertEqual(self.left(), ["演示-示例库（PG）", "演示-销售订单（PG）"])
        self.assertIn(f"引用方：报表 我的报表 (#{mine['id']})", self.notes_of(out, "演示-销售订单（PG）", "删除失败"))
        self.assertEqual(self.fake.reports, [mine])

    def test_already_gone_counts_as_deleted_other_errors_fail(self) -> None:
        self.seed_full()
        c21 = next(c for c in self.fake.charts if c["name"] == "演示-未付款订单数（可删除）")
        # gone between listing and deleting (someone else deleted it): the DELETE answers 404
        original = self.fake.delete

        def delete_after_someone_else(kind: str, rid: str, me: Dict[str, Any]) -> Tuple[int, Any, List[str]]:
            if kind == "charts" and int(rid) == c21["id"] and c21 in self.fake.charts:
                self.fake.charts.remove(c21)
            return original(kind, rid, me)

        self.fake.delete = delete_after_someone_else  # type: ignore[method-assign]
        self.fake.faults[r"DELETE /api/charts/\d+"] = 1  # the first chart DELETE answers 500
        code, out, _ = self.run_seed("--purge", "--yes")
        self.assertEqual(code, 1, out)
        self.assertEqual(self.statuses(out, "演示-未付款订单数（可删除）"), ["已删除"])
        self.assertIn("删除时已不存在", self.notes_of(out, "演示-未付款订单数（可删除）", "已删除"))
        failed = [m.group(1) for m in map(re.compile(r"^\[删除失败\] 图表 (.+) \(#\d+\)$").match, out.splitlines())
                  if m]
        self.assertEqual(len(failed), 1, out)
        notes = self.notes_of(out, failed[0], "删除失败")
        self.assertIn("INTERNAL_ERROR", notes)
        self.assertNotIn("引用方", notes)

    def test_conflict_without_reference_list(self) -> None:
        self.seed_full()
        self.fake.fk_fallback = True
        c21 = next(c for c in self.fake.charts if c["name"] == "演示-未付款订单数（可删除）")
        self.add("dashboards", "admin", name="我的看板", filters=[], layout=[{"chartId": c21["id"]}])
        code, out, _ = self.run_seed("--purge", "--yes")
        self.assertEqual(code, 1)
        self.assertIn("引用方未知", self.notes_of(out, "演示-未付款订单数（可删除）", "删除失败"))

    def test_conflict_with_more_than_50_referrers(self) -> None:
        self.seed_full()
        c21 = next(c for c in self.fake.charts if c["name"] == "演示-未付款订单数（可删除）")
        for i in range(60):
            self.add("dashboards", "admin", name=f"我的看板 {i}", filters=[], layout=[{"chartId": c21["id"]}])
        code, out, _ = self.run_seed("--purge", "--yes")
        self.assertEqual(code, 1)
        notes = self.notes_of(out, "演示-未付款订单数（可删除）", "删除失败")
        self.assertEqual(notes.count("引用方：仪表盘"), 50)
        self.assertIn("引用方共 60 个，以上只列出 50 个", notes)

    def test_purge_then_seed_rebuilds(self) -> None:
        self.seed_full()
        code, out, _ = self.run_seed("--purge", "--yes")
        self.assertEqual(code, 0, out)
        self.assertIn("已删除 40，删除失败 0，未删除 0", out)
        self.assertEqual(self.left(), [])
        self.assertEqual({k: len(v) for k, v in self.fake.collections().items()},
                         {"users": 1, "datasources": 0, "datasets": 0, "charts": 0, "dashboards": 0, "reports": 0})
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertIn("新建 40", out)
        code, out, _ = self.run_seed()
        self.assertEqual(code, 0, out)
        self.assertIn("已做完 40", out)

    def test_every_page_is_listed(self) -> None:
        self.seed_full()
        own = self.own_dataset()
        # prefixed fillers in front, so the manifest charts and users are on page 2 and later
        self.fake.charts[:0] = [dict(name=f"演示-填充 {i}", chartType="KPI", datasetId=own["id"], id=self.fake.new_id(),
                                     ownerId=1, ownerName="x", version=0) for i in range(150)]
        self.fake.users[1:1] = [self.fake._user(f"demo-filler{i}", "x", "VIEWER", "Filler-Passw0rd")
                                for i in range(150)]
        code, out, _ = self.run_seed("--purge", "--yes")
        self.assertEqual(code, 0, out)
        self.assertEqual(self.left(), [])
        self.assertIn("已删除 40，删除失败 0，未删除 300", out)

    def test_purge_lists_in_fixed_order(self) -> None:
        """#235: purge listing pages in `createdAt,asc` order too (every page, every kind)."""
        self.seed_full()
        own = self.own_dataset()
        self.fake.charts[:0] = [dict(name=f"演示-填充 {i}", chartType="KPI", datasetId=own["id"], id=self.fake.new_id(),
                                     ownerId=1, ownerName="x", version=0) for i in range(150)]
        self.fake.list_queries.clear()
        code, out, _ = self.run_seed("--purge")
        self.assertEqual(code, 0, out)
        seen = {(p, q["page"][0]) for p, q in self.fake.list_queries}
        self.assertEqual({p for p, _ in seen}, {f"/api/{k}" for k in SORT_FIELDS})
        self.assertIn(("/api/charts", "2"), seen)
        for path, query in self.fake.list_queries:
            self.assertEqual(query.get("sort"), ["createdAt,asc"], (path, query))

    def test_fixed_sort_is_allowed_by_every_list_endpoint(self) -> None:
        """LIST_SORT against openapi.yaml itself (the fake's SORT_FIELDS is a copy of it)."""
        field, direction = sd.LIST_SORT.split(",")
        self.assertEqual(direction, "asc")
        spec = (ROOT / "docs" / "03-设计" / "openapi.yaml").read_text(encoding="utf-8")
        for kind, fields in SORT_FIELDS.items():
            m = re.search(rf"^  /api/{kind}:\n(?:(?!^  /).*\n)*?\s+x-sort-fields: \[([^\]]*)\]", spec, re.M)
            self.assertIsNotNone(m, kind)
            listed = {f.strip() for f in m.group(1).split(",")}
            self.assertEqual(listed, fields, kind)
            self.assertIn(field, listed, kind)

    def test_delete_paths_are_explicit(self) -> None:
        self.assertEqual(set(sd.DELETE_PATHS), set(sd.KIND_LABEL))
        for kind, path, _ in sd.PURGE_KINDS:
            self.assertEqual(sd.DELETE_PATHS[kind], path)
        self.assertEqual(sd.DELETE_PATHS["user"], "/api/users")

    def test_unknown_kind_raises_without_request(self) -> None:
        """#235: no default path; a wrong one would answer 404, which reads as "already deleted"."""
        calls: List[Tuple[str, str]] = []
        stub = types.SimpleNamespace(admin=types.SimpleNamespace(
            call=lambda method, path, **kw: calls.append((method, path))))
        item = sd.PurgeItem("widget", 7, "演示-x", "admin")
        with self.assertRaisesRegex(ValueError, "widget"):
            sd.Seeder.delete(stub, item)  # type: ignore[arg-type]
        self.assertEqual(calls, [])
        self.assertEqual((item.status, item.notes), ("", []))
        for kind in sd.DELETE_PATHS:  # every known kind still goes to its own path
            calls.clear()
            sd.Seeder.delete(stub, sd.PurgeItem(kind, 7, "演示-x", "admin"))  # type: ignore[arg-type]
            self.assertEqual(calls, [("DELETE", f"{sd.DELETE_PATHS[kind]}/7")])

    def test_listing_failure_deletes_nothing(self) -> None:
        self.seed_full()
        self.fake.faults["GET /api/datasources"] = 1  # the last kind listed: everything else is planned
        code, out, _ = self.run_seed("--purge", "--yes")
        self.assertEqual(code, 1)
        self.assertEqual(self.deletes(), [])
        self.assertIn("未删除任何资源", out)

    def test_never_deletes_the_admin_running_it(self) -> None:
        boss = self.fake._user("demo-viewer", "演示管理员", "ADMIN", ADMIN_PW)
        self.fake.users.append(boss)
        self.fake.users.append(self.fake._user("demo-editor2", "x", "EDITOR", "Other-Passw0rd"))
        code, out, err = self.run_seed("--purge", "--yes",
                                       environ=dict(self.environ, BI_ADMIN_USERNAME="demo-viewer"))
        self.assertEqual(code, 0, out + err)
        self.assertIn(boss, self.fake.users)
        self.assertEqual(self.statuses(out, "demo-viewer"), ["未删除"])
        self.assertIn("U0", self.notes_of(out, "demo-viewer", "未删除"))
        self.assertEqual(self.statuses(out, "demo-editor2"), ["已删除"])

    def test_editor_items_never_match_without_demo_editor(self) -> None:
        """No demo-editor → no expected owner for the editor's items: nothing with those names is deleted,
        not even an item the API returned without an owner."""
        own = self.own_dataset()
        self.add("charts", "admin", name="演示-商品清单", chartType="TABLE", datasetId=own["id"])  # C15 (editor)
        self.fake.charts.append({"id": self.fake.new_id(), "name": "演示-品类销售占比（环图）",  # C12 (editor)
                                 "chartType": "PIE", "datasetId": own["id"], "version": 0})  # no ownerId
        code, out, err = self.run_seed("--purge", "--yes")
        self.assertEqual(code, 0, out + err)
        self.assertEqual(self.deletes(), [])
        self.assertEqual(self.statuses(out, "演示-商品清单"), ["未删除"])
        self.assertEqual(self.statuses(out, "演示-品类销售占比（环图）"), ["未删除"])
        self.assertIn("清单为 demo-editor", self.notes_of(out, "演示-品类销售占比（环图）", "未删除"))

    def test_options(self) -> None:
        env = {"BI_ADMIN_USERNAME": "admin", "BI_ADMIN_PASSWORD": ADMIN_PW, "DEMO_USER_PASSWORD": "change-me-x"}
        code, out, err = self.run_seed("--purge", environ=env)  # no data source or (valid) demo password needed
        self.assertEqual(code, 0, out + err)
        self.assertIn("将删除 0，未删除 0", out)
        for argv, needle in ((["--yes"], "--yes"), (["--purge", "--yes", "--reset-demo-passwords"], "--reset"),
                             (["--purge", "--yes"], "BI_ADMIN_USERNAME")):
            self.fake.log.clear()
            environ = {"BI_ADMIN_PASSWORD": ADMIN_PW} if needle == "BI_ADMIN_USERNAME" else self.environ
            code, _, err = self.run_seed(*argv, environ=environ)
            self.assertEqual(code, 2, argv)
            self.assertIn(needle, err)
            self.assertEqual(self.fake.log, [], argv)


if __name__ == "__main__":
    unittest.main()
