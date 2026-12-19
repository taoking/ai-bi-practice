import io
import os
import subprocess
import sys
import tempfile
from pathlib import Path
import unittest
from contextlib import redirect_stdout
from unittest.mock import patch

from check_commit_emails import main, violations

USER = b"123+user@users.noreply.github.com"
BOT = b"noreply@anthropic.com"
PRIVATE = b"secret@example.org"


class CommitEmailsTest(unittest.TestCase):
    def test_allowed(self):
        message = b"subject\n\nCo-authored-by: Example <" + USER + b">\nCo-authored-by: Bot <" + BOT + b">"
        self.assertEqual(list(violations(USER, BOT, message)), [])

    def test_push_exception_only_for_github_committer(self):
        github = b"noreply@github.com"
        self.assertEqual(list(violations(USER, github, b"")), ["committer"])
        self.assertEqual(list(violations(USER, github, b"", push=True)), [])
        trailer = b"Co-authored-by: Example <" + github + b">"
        self.assertEqual(list(violations(github, PRIVATE, trailer, push=True)),
                         ["author", "committer", "co-author"])

    def test_exact_allowlist(self):
        for email in (b"", b"@users.noreply.github.com", USER + b".example.org",
                      b"other@anthropic.com", b"bad@" + USER, b"noreply@github.com"):
            with self.subTest(email=email):
                self.assertEqual(list(violations(email, email, b"")), ["author", "committer"])

    def test_multiple_and_malformed_trailers(self):
        for value in (b"X <" + PRIVATE + b">", PRIVATE, b"X", b"X <" + PRIVATE + b"> <" + BOT + b">"):
            message = b"Co-authored-by: Bot <" + BOT + b">\r\nco-AUTHORED-by : " + value
            self.assertEqual(list(violations(USER, USER, message)), ["co-author"])

    @patch("subprocess.check_output")
    def test_indented_continuations_do_not_leak(self, log):
        for indent in (b" ", b"\t"):
            message = b"Co-authored-by: Bot <" + BOT + b">\n" + indent + b"X <" + PRIVATE + b">"
            log.return_value = b"\0".join([b"a"*40, USER, USER, message, b""])
            with redirect_stdout(io.StringIO()) as output:
                self.assertEqual(main("base", "head"), 1)
            self.assertIn("invalid co-author", output.getvalue())
            self.assertNotIn("secret", output.getvalue())

    @patch("subprocess.check_output")
    def test_entire_range_without_disclosure(self, log):
        log.return_value = b"\0".join([
            b"a"*40, PRIVATE, USER, b"msg", b"b"*40, USER, PRIVATE,
            b"Co-authored-by: X <" + PRIVATE + b">", b"",
        ])
        with redirect_stdout(io.StringIO()) as output:
            self.assertEqual(main("base", "head"), 1)
        self.assertIn("base..head", log.call_args.args[0])
        self.assertEqual(output.getvalue().count("invalid"), 3)
        self.assertNotIn("secret", output.getvalue())

    @patch("subprocess.check_output", return_value=b"")
    def test_empty_range_fails(self, log):
        with redirect_stdout(io.StringIO()):
            self.assertEqual(main("base", "head"), 1)

    def test_real_git_range(self):
        script = Path(__file__).with_name("check_commit_emails.py").resolve()
        with tempfile.TemporaryDirectory() as repo:
            def git(*args):
                subprocess.run(["git", *args], cwd=repo, check=True, capture_output=True,
                               env={k: v for k, v in os.environ.items() if not k.startswith("GIT_")})

            git("init", "-q")
            git("config", "user.name", "Test")
            git("config", "commit.gpgsign", "false")
            git("config", "user.email", PRIVATE.decode())
            git("commit", "--allow-empty", "-m", "base")
            git("config", "user.email", USER.decode())
            git("commit", "--allow-empty", "-m", "allowed")
            git("commit", "--allow-empty", "-m", "invalid", "-m",
                "Co-authored-by: Example <secret@example.org>")
            git("commit", "--allow-empty", "-m", "allowed")
            for head, expected in (("HEAD~2", 0), ("HEAD", 1)):
                result = subprocess.run([sys.executable, script, "HEAD~3", head], cwd=repo,
                                        capture_output=True)
                self.assertEqual(result.returncode, expected)
                self.assertNotIn(b"secret", result.stdout + result.stderr)
