import io
import json
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import patch

import context_size


def request(tokens, **extra):
    usage = {"input_tokens": 1, "cache_read_input_tokens": tokens - 3, "cache_creation_input_tokens": 2}
    return json.dumps({"type": "assistant", "message": {"usage": usage}, **extra})


COMPACTED = json.dumps({"type": "system", "subtype": "compact_boundary"})


class ContextTokensTest(unittest.TestCase):
    def test_uses_latest_request(self):
        self.assertEqual(200, context_size.context_tokens([request(100), request(200)]))

    def test_ignores_subagents_and_broken_lines(self):
        lines = [request(100), request(900, isSidechain=True), "{broken", "[]"]
        self.assertEqual(100, context_size.context_tokens(lines))

    def test_ignores_entries_without_usage(self):
        lines = [request(100), json.dumps({"type": "assistant", "message": {"usage": {"input_tokens": 0}}})]
        self.assertEqual(100, context_size.context_tokens(lines))

    def test_compaction_resets_size(self):
        self.assertIsNone(context_size.context_tokens([request(900), COMPACTED]))
        self.assertEqual(50, context_size.context_tokens([request(900), COMPACTED, request(50)]))


class MainTest(unittest.TestCase):
    def run_main(self, lines, args=(), env=None, projects=("-some-project",)):
        with tempfile.TemporaryDirectory() as tmp:
            for name in projects:
                project = Path(tmp) / name
                project.mkdir()
                (project / "abc.jsonl").write_text("\n".join(lines), encoding="utf-8")
            env = {"CLAUDE_CODE_SESSION_ID": "abc"} if env is None else env
            with patch.object(context_size, "PROJECTS", Path(tmp)), \
                    patch.dict(context_size.os.environ, env, clear=True), \
                    redirect_stdout(io.StringIO()) as out, redirect_stderr(io.StringIO()) as err:
                return context_size.main(list(args)), out.getvalue(), err.getvalue()

    def test_default_limit_boundary(self):
        self.assertEqual(0, self.run_main([request(279_999)])[0])
        status, output, _ = self.run_main([request(280_000)])
        self.assertEqual(3, status)
        self.assertIn("WRAP UP", output)

    def test_custom_limit(self):
        self.assertEqual(3, self.run_main([request(100)], args=["--limit", "100"])[0])
        self.assertEqual(0, self.run_main([request(300_000)], args=["--limit", "300001"])[0])

    def test_missing_and_ambiguous_transcripts(self):
        status, _, error = self.run_main([], projects=())
        self.assertEqual(1, status)
        self.assertIn("no transcript found", error)
        status, _, error = self.run_main([request(100)], projects=("-a", "-b"))
        self.assertEqual(1, status)
        self.assertIn("several transcripts found", error)

    def test_unknown_size_is_an_error(self):
        self.assertEqual(1, self.run_main([COMPACTED])[0])
        self.assertEqual(1, self.run_main([request(100)], env={})[0])


if __name__ == "__main__":
    unittest.main()
