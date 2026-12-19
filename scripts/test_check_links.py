import io
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

import check_links


class CheckLinksTest(unittest.TestCase):
    def check(self, markdown):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            (root / "docs").mkdir()
            (root / "docs/page.md").write_text(markdown, encoding="utf-8")
            with patch.object(check_links, "ROOT", root), redirect_stdout(io.StringIO()) as output:
                status = check_links.main()
            return status, output.getvalue()

    def test_outside_warns_with_original_line_number(self):
        status, output = self.check(
            "```md\n[example](../../ignored)\n```\n\n"
            "[a](../../outside) [b](../%2E%2E/other#anchor)\n"
            "[web](https://example.org) [local](../docs/page.md)\n"
        )
        self.assertEqual(status, 0)
        self.assertEqual(output.count("WARNING:"), 2)
        self.assertIn("docs/page.md:5 -> ../../outside", output)
        self.assertIn("docs/page.md:5 -> ../%2E%2E/other#anchor", output)
        self.assertIn("checked 1 relative links", output)

    def test_missing_inside_still_fails(self):
        status, output = self.check("[a](../../outside) [b](../missing.md)")
        self.assertEqual(status, 1)
        self.assertIn("BROKEN: docs/page.md -> ../missing.md", output)
