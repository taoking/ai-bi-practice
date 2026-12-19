"""Exercise ajv-cli output handling without downloading tools."""
import io
import subprocess
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock

import check_spec_samples as samples


class SampleExitTest(unittest.TestCase):
    def run_check(self, status, stdout="", stderr=""):
        result = subprocess.CompletedProcess(["npx"], status, stdout, stderr)
        files = [Path("first.json"), Path("second[1].json")]
        errors = io.StringIO()
        with mock.patch.object(samples.contract_scope, "load_contract", return_value={"components": {"schemas": {}}}), \
                mock.patch.object(samples, "groups", return_value={"valid": (files, True)}), \
                mock.patch.object(subprocess, "run", return_value=result), \
                redirect_stdout(io.StringIO()), redirect_stderr(errors):
            code = samples.main()
        return code, errors.getvalue()

    def test_all_pass(self):
        self.assertEqual(self.run_check(0, "first.json passed test\nsecond[1].json passed test\n"), (0, ""))

    def test_sample_failure(self):
        self.assertEqual(self.run_check(1, "first.json passed test\n", "second[1].json failed test\n"), (1, ""))

    def test_schema_error(self):
        code, errors = self.run_check(1, stderr="schema is invalid")
        self.assertEqual(code, 2)
        self.assertIn("ToolError", errors)
        self.assertIn("first.json", errors)
        self.assertIn("second[1].json", errors)

    def test_partial_results_even_with_success_status(self):
        code, errors = self.run_check(0, "first.json passed test\n", "warning " * 100)
        self.assertEqual(code, 2)
        self.assertIn("ToolError", errors)
        self.assertIn("second[1].json", errors)
        self.assertNotIn("first.json", errors)


if __name__ == "__main__":
    unittest.main()
