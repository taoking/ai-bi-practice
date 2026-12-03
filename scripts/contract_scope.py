#!/usr/bin/env python3
"""Contract diff check (PRD US-85, 架构 §5.2).

Compares the hand-written contract (docs/03-设计/openapi.yaml) with the springdoc export of the
running backend (backend/target/openapi-actual.json, written by OpenApiExportIT), scoped by sprint:

  cut        x-cut-tier <= CONTRACT_CUT_TIER (regardless of x-sprint)
  delivered  x-sprint <  CONTRACT_SPRINT
  current    x-sprint == CONTRACT_SPRINT
  future     x-sprint >  CONTRACT_SPRINT

Failures ("差异"): an exported operation that is not in the contract; a delivered operation missing
from the export; a cut operation present in the export; any structural difference (oasdiff) on an
operation that is present in both. Missing current operations are listed as "本期未实现", future ones
only listed.

Only structure is compared: paths, methods, parameters, request bodies and 2xx response bodies,
with every $ref inlined (so components that no compared operation uses never count). Things
springdoc cannot infer are dropped from both sides first: error responses, headers, security,
operation ids, x-* extensions, validation keywords (lengths, formats, patterns...), nullability and
`const`. Request parameters and bodies keep `required` and `enum` (springdoc reads them from Bean
Validation and Java enums); response bodies keep only property names and types, because response
records carry no such annotations.

Exit codes: 0 no differences, 1 differences found, 2 usage or tool error.
"""
import argparse
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_CONTRACT = ROOT / "docs" / "03-设计" / "openapi.yaml"
DEFAULT_ACTUAL = ROOT / "backend" / "target" / "openapi-actual.json"
REDOCLY = "@redocly/cli@2.84.0"  # same version as the docs job (ADR-001)

METHODS = ("get", "put", "post", "delete", "options", "head", "patch", "trace")
OP_DROP = ("operationId", "security", "tags", "summary", "description", "externalDocs", "servers")
SCHEMA_DROP = {
    "format", "minLength", "maxLength", "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum",
    "multipleOf", "pattern", "minItems", "maxItems", "uniqueItems", "minProperties", "maxProperties",
    "readOnly", "writeOnly", "default", "example", "examples", "title", "description", "deprecated",
    "const", "nullable",
}
RESPONSE_DROP = SCHEMA_DROP | {"required", "enum"}
OASDIFF_EXCLUDE = "description,examples,extensions,summary,title,tags,servers"


def op_key(method: str, path: str) -> tuple[str, str]:
    """Method plus path with parameter names erased: /api/users/{id} == /api/users/{userId}."""
    return method.upper(), re.sub(r"\{[^}]*\}", "{}", path)


def operations(spec: dict) -> dict:
    """{key: (path, method, operation)} for every operation in the spec."""
    ops = {}
    for path, item in spec.get("paths", {}).items():
        for method, op in item.items():
            if method in METHODS:
                ops[op_key(method, path)] = (path, method, op)
    return ops


def group(op: dict, sprint: int, cut_tier: int) -> str:
    tier = op.get("x-cut-tier")
    if tier is not None and tier <= cut_tier:
        return "cut"
    s = op.get("x-sprint")
    if s is None:
        raise ValueError("operation without x-sprint")
    if s < sprint:
        return "delivered"
    return "current" if s == sprint else "future"


def inline_refs(node, spec: dict, seen: tuple = ()):
    """Replace local $refs with copies of their targets; a $ref back into an enclosing one stays."""
    if isinstance(node, list):
        return [inline_refs(n, spec, seen) for n in node]
    if not isinstance(node, dict):
        return node
    ref = node.get("$ref")
    if isinstance(ref, str) and ref.startswith("#/"):
        if ref in seen:
            return {"$ref": ref}
        target = spec
        for part in ref[2:].split("/"):
            target = target[part.replace("~1", "/").replace("~0", "~")]
        return inline_refs(target, spec, seen + (ref,))
    return {k: inline_refs(v, spec, seen) for k, v in node.items()}


def strip_schema(node, drop=SCHEMA_DROP):
    """Drop the given keywords recursively; collapse `type: [T, "null"]` and `oneOf: [X, null]` to the non-null part.

    "properties" maps property names to schemas, so its keys are never treated as keywords.
    """
    if isinstance(node, list):
        return [strip_schema(n, drop) for n in node]
    if not isinstance(node, dict):
        return node
    for key in ("oneOf", "anyOf"):
        branches = node.get(key)
        if isinstance(branches, list) and {"type": "null"} in branches:
            rest = [b for b in branches if b != {"type": "null"}]
            if len(rest) == 1:  # nullable wrapper: oneOf [X, null] is X
                merged = {k: v for k, v in node.items() if k != key}
                merged.update(rest[0])
                return strip_schema(merged, drop)
    out = {}
    for k, v in node.items():
        if k.startswith("x-") or k in drop:
            continue
        if k == "properties" and isinstance(v, dict):
            out[k] = {name: strip_schema(s, drop) for name, s in v.items()}
        elif k == "type" and isinstance(v, list):
            types = [t for t in v if t != "null"]
            out[k] = types[0] if len(types) == 1 else types
        else:
            out[k] = strip_schema(v, drop)
    return out


def normalize(spec: dict, keep: set) -> dict:
    """A copy with only the operations in `keep` and only what the check compares."""
    out = {"openapi": spec.get("openapi", "3.1.0"), "info": {"title": "scope", "version": "0"}, "paths": {}}
    for path, item in spec.get("paths", {}).items():
        item = inline_refs(item, spec)
        new_item = {}
        shared = [strip_schema(p) for p in item.get("parameters", [])]
        for method, op in item.items():
            if method not in METHODS or op_key(method, path) not in keep:
                continue
            op = {k: v for k, v in op.items() if k not in OP_DROP and not k.startswith("x-")}
            params = shared + [strip_schema(p) for p in op.get("parameters", [])]
            if params:
                op["parameters"] = params
            if "requestBody" in op:
                op["requestBody"] = strip_schema(op["requestBody"])
            responses = {}
            for code, resp in op.get("responses", {}).items():
                if str(code).startswith("2"):
                    resp = {k: v for k, v in resp.items() if k != "headers"}
                    responses[str(code)] = strip_schema(resp, RESPONSE_DROP)
            op["responses"] = responses
            new_item[method] = op
        if new_item:
            out["paths"][path] = new_item
    return out


def load_contract(path: Path) -> dict:
    if path.suffix == ".json":
        return json.loads(path.read_text(encoding="utf-8"))
    # YAML: let Redocly resolve it into JSON (no PyYAML on the runner)
    with tempfile.TemporaryDirectory() as tmp:
        out = Path(tmp) / "contract.json"
        subprocess.run(["npx", "--yes", REDOCLY, "bundle", str(path), "--ext", "json", "-o", str(out)],
                       check=True, stdout=subprocess.DEVNULL)
        return json.loads(out.read_text(encoding="utf-8"))


def run_oasdiff(oasdiff: str, base: dict, revision: dict) -> dict:
    with tempfile.TemporaryDirectory() as tmp:
        b, r = Path(tmp) / "base.json", Path(tmp) / "revision.json"
        b.write_text(json.dumps(base, ensure_ascii=False), encoding="utf-8")
        r.write_text(json.dumps(revision, ensure_ascii=False), encoding="utf-8")
        res = subprocess.run([oasdiff, "diff", str(b), str(r), "-f", "json", "-e", OASDIFF_EXCLUDE,
                              "--allow-external-refs=false"],
                             check=True, capture_output=True, text=True)
    text = res.stdout.strip()
    return json.loads(text) if text else {}


def structural_diffs(paths_diff: dict) -> list[tuple[str, str, object]]:
    """Flatten oasdiff's paths section into (METHOD, path, detail) rows.

    Only the paths section counts: components that no compared operation references are ignored
    (架构 §5.2 待核实项).
    """
    rows = []
    for path in paths_diff.get("added", []) or []:
        rows.append(("*", path, "导出里多出的路径"))
    for path in paths_diff.get("deleted", []) or []:
        rows.append(("*", path, "导出里缺少的路径"))
    for path, item in (paths_diff.get("modified") or {}).items():
        ops = item.get("operations", {})
        for method in ops.get("added", []) or []:
            rows.append((method, path, "导出里多出的操作"))
        for method in ops.get("deleted", []) or []:
            rows.append((method, path, "导出里缺少的操作"))
        for method, detail in (ops.get("modified") or {}).items():
            rows.append((method, path, detail))
        rest = {k: v for k, v in item.items() if k != "operations"}
        if rest:
            rows.append(("*", path, rest))
    return rows


def check(contract: dict, actual: dict, sprint: int, cut_tier: int, oasdiff: str) -> dict:
    c_ops, a_ops = operations(contract), operations(actual)
    groups = {k: group(op, sprint, cut_tier) for k, (_, _, op) in c_ops.items()}
    report = {"diff": [], "current_missing": [], "future": [], "cut": []}

    def shown(k):  # method and path as written in the contract (or the export)
        path, _, _ = c_ops.get(k) or a_ops[k]
        return k[0], path

    for k in sorted(a_ops):
        if k not in c_ops:
            report["diff"].append((shown(k), "导出里有、契约里没有的操作"))
    for k in sorted(c_ops):
        g, present = groups[k], k in a_ops
        if g == "cut":
            report["cut"].append((shown(k), present))
            if present:
                report["diff"].append((shown(k), "已砍的操作出现在导出里"))
        elif g == "delivered" and not present:
            report["diff"].append((shown(k), "已交付的操作在导出里缺失（回归）"))
        elif g == "current" and not present:
            report["current_missing"].append(shown(k))
        elif g == "future":
            report["future"].append((shown(k), present))

    compared = {k for k in c_ops if k in a_ops and groups[k] != "cut"}
    paths_diff = run_oasdiff(oasdiff, normalize(contract, compared), normalize(actual, compared)).get("paths", {})
    for method, path, detail in structural_diffs(paths_diff):
        report["diff"].append(((method.upper(), path), detail))
    report["compared"] = len(compared)
    return report


def render(report: dict, sprint: int, cut_tier: int) -> str:
    def fmt(k):
        return f"`{k[0]} {k[1]}`"

    lines = [f"# 契约差异检查（CONTRACT_SPRINT={sprint}，CONTRACT_CUT_TIER={cut_tier}）", "",
             f"比较了 {report['compared']} 个操作。", "", f"## 差异（{len(report['diff'])}）", ""]
    if not report["diff"]:
        lines.append("无。")
    for k, detail in report["diff"]:
        if isinstance(detail, str):
            lines.append(f"- {fmt(k)}：{detail}")
        else:
            lines += [f"- {fmt(k)}：结构不一致（左为契约，右为导出）", "", "```json",
                      json.dumps(detail, ensure_ascii=False, indent=2), "```", ""]
    lines += ["", f"## 本期未实现（{len(report['current_missing'])}）", ""]
    lines += [f"- {fmt(k)}" for k in report["current_missing"]] or ["无。"]
    lines += ["", f"## 未来操作（{len(report['future'])}）", ""]
    lines += [f"- {fmt(k)}{'（提前实现）' if p else ''}" for k, p in report["future"]] or ["无。"]
    lines += ["", f"## 已砍操作（{len(report['cut'])}）", ""]
    lines += [f"- {fmt(k)}{'（出现在导出里）' if p else ''}" for k, p in report["cut"]] or ["无。"]
    return "\n".join(lines) + "\n"


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--contract", type=Path, default=DEFAULT_CONTRACT)
    ap.add_argument("--actual", type=Path, default=DEFAULT_ACTUAL)
    ap.add_argument("--sprint", type=int, default=os.environ.get("CONTRACT_SPRINT"))
    ap.add_argument("--cut-tier", type=int, default=os.environ.get("CONTRACT_CUT_TIER", 0))
    ap.add_argument("--oasdiff", default=os.environ.get("OASDIFF", "oasdiff"))
    ap.add_argument("--report", type=Path, help="also write the Markdown report here")
    args = ap.parse_args(argv)
    if args.sprint is None:
        ap.error("--sprint or CONTRACT_SPRINT is required")
    try:
        report = check(load_contract(args.contract), json.loads(args.actual.read_text(encoding="utf-8")),
                       int(args.sprint), int(args.cut_tier), args.oasdiff)
    except (OSError, ValueError, subprocess.CalledProcessError) as e:
        print(f"contract_scope: {e}", file=sys.stderr)
        return 2
    text = render(report, int(args.sprint), int(args.cut_tier))
    print(text)
    if args.report:
        args.report.write_text(text, encoding="utf-8")
    return 1 if report["diff"] else 0


if __name__ == "__main__":
    sys.exit(main())
