"""Check raw identities in commits reachable from PR head but not base."""
import re
import subprocess
import sys

ALLOWED = re.compile(rb"[^@<>\s]+@users\.noreply\.github\.com|noreply@anthropic\.com")
COAUTHOR = re.compile(rb"^[ \t]*Co-authored-by[ \t]*:", re.I)


def violations(author, committer, message):
    if not ALLOWED.fullmatch(author):
        yield "author"
    if not ALLOWED.fullmatch(committer):
        yield "committer"
    lines = message.splitlines()
    for index, line in enumerate(lines):
        marker = COAUTHOR.match(line)
        if marker:
            value = line[marker.end():].strip()
            match = re.fullmatch(rb"[^<>@]*<([^<>]+)>", value)
            # Git treats indented lines as part of the preceding trailer.
            following = lines[index + 1] if index + 1 < len(lines) else b""
            continued = following.startswith((b" ", b"\t")) and following.strip()
            if continued or not match or not ALLOWED.fullmatch(match[1]):
                yield "co-author"


def main(base, head):
    # Avoid mailmap substitutions, GitHub's synthetic merge and log output of raw identities.
    data = subprocess.check_output([
        "git", "log", "--no-show-signature", "-z", "--format=%H%x00%ae%x00%ce%x00%B",
        f"{base}..{head}", "--",
    ], stderr=subprocess.DEVNULL)
    fields = data.split(b"\0")
    if not data or fields.pop() or len(fields) % 4:
        print("Missing or invalid commit data")
        return 1
    failed = False
    for index in range(0, len(fields), 4):
        sha, author, committer, message = fields[index:index + 4]
        for role in violations(author, committer, message):
            print(f"{sha[:12].decode('ascii')}: invalid {role} email, use a noreply address")
            failed = True
    print(f"Checked {len(fields) // 4} commits")
    return int(failed)


if __name__ == "__main__":
    sys.exit(main(*sys.argv[1:]))
