#!/usr/bin/env python3
"""Check that relative links in Markdown files point to existing files.

Links that leave the repository (e.g. ../01-产品/... into the parent knowledge base)
only produce warnings, because CI only has this repository checked out.
"""
import re
import sys
from pathlib import Path
from urllib.parse import unquote

ROOT = Path(__file__).resolve().parent.parent
LINK = re.compile(r"\[[^\]]*\]\(([^)\s]+)(?:\s+\"[^\"]*\")?\)")
SKIP_DIRS = {".git", "node_modules", "target", "dist"}


def main() -> int:
    broken = []
    checked = 0
    for md in ROOT.rglob("*.md"):
        if any(part in SKIP_DIRS for part in md.relative_to(ROOT).parts):
            continue
        text = md.read_text(encoding="utf-8")
        # ignore fenced code blocks
        text = re.sub(r"```.*?```", lambda m: "\n" * m[0].count("\n"), text, flags=re.S)
        for match in LINK.finditer(text):
            target = match[1]
            if re.match(r"^[a-z]+:", target) or target.startswith("#"):
                continue
            path = unquote(target.split("#", 1)[0])
            if not path:
                continue
            resolved = (md.parent / path).resolve()
            if not resolved.is_relative_to(ROOT):
                if not path.startswith("/"):
                    line = text.count("\n", 0, match.start()) + 1
                    print(f"WARNING: {md.relative_to(ROOT)}:{line} -> {target} (outside repository)")
                continue
            checked += 1
            if not resolved.exists():
                broken.append(f"{md.relative_to(ROOT)} -> {target}")
    print(f"checked {checked} relative links")
    for b in broken:
        print(f"BROKEN: {b}")
    return 1 if broken else 0


if __name__ == "__main__":
    sys.exit(main())
