#!/usr/bin/env python3
"""Print the main session's context size, read from the local Claude Code transcript.

Run it from the main session. Exit code: 0 below the limit, 3 at or above it,
1 when the size cannot be determined.
"""
import argparse
import json
import os
import sys
from pathlib import Path

LIMIT = 280_000
PROJECTS = Path.home() / ".claude" / "projects"
USAGE_KEYS = ("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens")


def context_tokens(lines):
    """Return the context size of the latest main-session request, or None."""
    latest = None
    for line in lines:
        try:
            entry = json.loads(line)
        except ValueError:
            continue
        if not isinstance(entry, dict) or entry.get("isSidechain"):
            continue
        if entry.get("subtype") == "compact_boundary":
            # sizes recorded before a compaction no longer apply
            latest = None
            continue
        if entry.get("type") != "assistant":
            continue
        usage = (entry.get("message") or {}).get("usage") or {}
        total = sum(usage.get(key) or 0 for key in USAGE_KEYS)
        if total:
            latest = total
    return latest


def find_transcripts(session_id):
    return sorted(PROJECTS.glob(f"*/{session_id}.jsonl"))


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--limit", type=int, default=LIMIT)
    args = parser.parse_args(argv)

    session_id = os.environ.get("CLAUDE_CODE_SESSION_ID")
    if not session_id:
        print("CLAUDE_CODE_SESSION_ID is not set; run this inside Claude Code", file=sys.stderr)
        return 1
    transcripts = find_transcripts(session_id)
    if len(transcripts) != 1:
        problem = "several transcripts" if transcripts else "no transcript"
        print(f"{problem} found for session {session_id}", file=sys.stderr)
        return 1
    with transcripts[0].open(encoding="utf-8", errors="replace") as lines:
        tokens = context_tokens(lines)
    if tokens is None:
        print("no usage recorded yet", file=sys.stderr)
        return 1
    over = tokens >= args.limit
    print(f"context: {tokens:,} tokens, limit {args.limit:,}: {'WRAP UP' if over else 'continue'}")
    return 3 if over else 0


if __name__ == "__main__":
    sys.exit(main())
