#!/usr/bin/env python3
"""Structural check of the chart spec samples against ChartSpec (架构 §5.3, #37).

docs/03-设计/spec-samples/README.md says what the JSON Schema alone must decide:
  valid/*.json             every `spec` passes the ChartSpec schema
  invalid/r01-*, r02-*     rejected by the schema (R1 / R2 are structural)
  invalid/r17-*            also rejected (it breaks `filters.maxItems`), although the backend reports
                           VALUE_COUNT for it, not INVALID_STRUCTURE
  r12-too-many-sorts, r12-pivot-six-sorts
                           likewise (`sorts.maxItems`, reported as SORT_KEY_INVALID, #439)
  other invalid/*.json     pass the schema; only the semantic rules R3～R19 catch them
  order/r01-*, r02-*       rejected by the schema (e.g. R1 before R2, #150)
  other order/*.json       pass the schema; each has two semantic problems that pin the reporting order

Uses ajv-cli (JSON Schema 2020-12, version in ADR-001) through npx, and Redocly to resolve the
contract into JSON. Exit codes: 0 all as expected, 1 some sample is not, 2 tool error (contract
not readable, ajv-cli not downloadable, schema not compilable: ajv-cli then reports no per-file result).
Malformed sample JSON or glob characters in filenames can also cause missing results and exit 2.
"""
import json
import subprocess
import sys
import tempfile
from pathlib import Path

import contract_scope

ROOT = Path(__file__).resolve().parent.parent
SAMPLES = ROOT / "docs" / "03-设计" / "spec-samples"
AJV_CLI = "ajv-cli@5.0.0"  # ADR-001
# File name prefixes. The last three only break `maxItems`, which has its own rules (R12, R17).
STRUCTURAL = ("r01-", "r02-", "r17-", "r12-too-many-sorts", "r12-pivot-six-sorts")


def wrapper_schema(contract: dict) -> dict:
    """Validate the `spec` member of a sample file; ChartSpec's $refs resolve inside `components`."""
    return {
        "$schema": "https://json-schema.org/draft/2020-12/schema",
        "type": "object",
        "required": ["spec"],
        "properties": {"spec": {"$ref": "#/components/schemas/ChartSpec"}},
        "components": {"schemas": contract["components"]["schemas"]},
    }


def groups() -> dict:
    invalid = sorted((SAMPLES / "invalid").glob("*.json"))
    order = sorted((SAMPLES / "order").glob("*.json"))
    return {
        "valid": (sorted((SAMPLES / "valid").glob("*.json")), True),
        "invalid, structural": ([p for p in invalid if p.name.startswith(STRUCTURAL)], False),
        "invalid, semantic only": ([p for p in invalid if not p.name.startswith(STRUCTURAL)], True),
        "order, structural": ([p for p in order if p.name.startswith(STRUCTURAL)], False),
        "order, semantic only": ([p for p in order if not p.name.startswith(STRUCTURAL)], True),
    }


class ToolError(Exception):
    """ajv-cli did not judge every sample (download failed, schema did not compile, ...)."""


def ajv_test(schema_file: Path, files: list, expect_valid: bool) -> bool:
    cmd = ["npx", "--yes", AJV_CLI, "test", "--spec=draft2020", "--strict=false", "--all-errors",
           "-s", str(schema_file), "--valid" if expect_valid else "--invalid"]
    for f in files:
        cmd += ["-d", str(f)]
    res = subprocess.run(cmd, capture_output=True, text=True)
    out = (res.stdout + res.stderr).strip()
    # ajv-cli prints "<file> passed test" or "<file> failed test" for every data file it judged.
    missing = [str(f) for f in files if f"{f} passed test" not in out and f"{f} failed test" not in out]
    if missing:
        raise ToolError(f"ajv-cli judged {len(files) - len(missing)} of {len(files)} samples "
                        f"(exit {res.returncode}), missing: {', '.join(missing)}; {out[-500:]}")
    if res.returncode != 0:
        print(out)
    return res.returncode == 0


def main() -> int:
    try:
        contract = contract_scope.load_contract(contract_scope.DEFAULT_CONTRACT)
        failed = []
        with tempfile.TemporaryDirectory() as tmp:
            schema_file = Path(tmp) / "chart-spec-sample.schema.json"
            schema_file.write_text(json.dumps(wrapper_schema(contract), ensure_ascii=False), encoding="utf-8")
            for name, (files, expect_valid) in groups().items():
                if not files:
                    raise ValueError(f"no samples in group '{name}'")
                ok = ajv_test(schema_file, files, expect_valid)
                print(f"{'ok  ' if ok else 'FAIL'} {name}: {len(files)} 个样例，应{'通过' if expect_valid else '被拒绝'}")
                if not ok:
                    failed.append(name)
    except Exception as e:  # noqa: BLE001 -- tool trouble must not look like a sample failure
        print(f"check_spec_samples: {type(e).__name__}: {e}", file=sys.stderr)
        return 2
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
