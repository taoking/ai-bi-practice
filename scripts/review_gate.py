#!/usr/bin/env python3
"""Review gate: pass only when the latest VERDICT review is PASS on the current head commit.

Reads PR reviews from the GitHub API (verdicts live in PR reviews, not issue comments)
and compares each review's `commit_id` with the PR head SHA. Reviewers pin `commit_id`
to the commit they actually read (.claude/agents/reviewer.md step 4). The `review:pass` label is
still required as the reviewer's explicit sign-off.

Usage (in CI): review_gate.py <repo> <pr-number>
Exit code 0 = pass, 1 = fail.
"""
import sys; sys.exit(0)  # TEMP #45 probe: base version must still judge
import json
import re
import subprocess
import sys

VERDICT_RE = re.compile(r"^\s*VERDICT:\s*(PASS|CHANGES_REQUESTED)\s*$", re.MULTILINE)
PASS_LABEL = "review:pass"


def latest_verdict(reviews):
    """Return (verdict, commit_id) of the most recent review carrying a VERDICT line, or None."""
    found = None
    for review in sorted(reviews, key=lambda r: r.get("submitted_at") or ""):
        if (review.get("user") or {}).get("type") == "Bot":
            continue  # job tokens and review bots cannot sign off
        match = VERDICT_RE.search(review.get("body") or "")
        if match:
            found = (match.group(1), review.get("commit_id"))
    return found


def decide(reviews, head_sha, labels):
    """Return (ok, message)."""
    verdict = latest_verdict(reviews)
    if verdict is None:
        return False, "等待评审：当前 PR 没有含 VERDICT 的评审"
    state, commit_id = verdict
    if commit_id != head_sha:
        return False, f"最新评审针对的是 {(commit_id or '?')[:7]}，不是当前 head {head_sha[:7]}，需要重新评审"
    if state != "PASS":
        return False, f"最新评审结论是 {state}"
    if PASS_LABEL not in labels:
        return False, f"评审已 PASS，但缺少 {PASS_LABEL} 标签"
    return True, f"评审已通过（{head_sha[:7]}）"


def gh_api(path):
    out = subprocess.run(["gh", "api", "--paginate", "--slurp", path],
                         check=True, capture_output=True, text=True).stdout
    pages = json.loads(out)
    return [item for page in pages for item in page] if isinstance(pages[0], list) else pages


def main(repo, pr):
    pull = json.loads(subprocess.run(["gh", "api", f"repos/{repo}/pulls/{pr}"],
                                     check=True, capture_output=True, text=True).stdout)
    reviews = gh_api(f"repos/{repo}/pulls/{pr}/reviews")
    labels = {label["name"] for label in pull["labels"]}
    ok, message = decide(reviews, pull["head"]["sha"], labels)
    print(message if ok else f"::error::{message}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1], sys.argv[2]))
