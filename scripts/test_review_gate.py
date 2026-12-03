import unittest

from review_gate import decide

HEAD = "b" * 40
OLD = "a" * 40


def review(verdict, commit, at, body=None):
    return {"body": body if body is not None else f"## 评审结论\nVERDICT: {verdict}\n",
            "commit_id": commit, "submitted_at": at}


class DecideTest(unittest.TestCase):
    def test_no_review_fails(self):
        ok, _ = decide([], HEAD, {"review:pass"})
        self.assertFalse(ok)

    def test_pass_on_old_commit_fails(self):
        ok, _ = decide([review("PASS", OLD, "2026-11-30T10:00:00Z")], HEAD, {"review:pass"})
        self.assertFalse(ok)

    def test_latest_changes_requested_fails(self):
        reviews = [review("PASS", HEAD, "2026-11-30T10:00:00Z"),
                   review("CHANGES_REQUESTED", HEAD, "2026-11-30T11:00:00Z")]
        ok, _ = decide(reviews, HEAD, {"review:pass"})
        self.assertFalse(ok)

    def test_pass_on_head_with_label_passes(self):
        reviews = [review("CHANGES_REQUESTED", OLD, "2026-11-30T10:00:00Z"),
                   review("PASS", HEAD, "2026-11-30T11:00:00Z")]
        ok, _ = decide(reviews, HEAD, {"review:pass"})
        self.assertTrue(ok)

    def test_pass_without_label_fails(self):
        ok, _ = decide([review("PASS", HEAD, "2026-11-30T11:00:00Z")], HEAD, set())
        self.assertFalse(ok)

    def test_reviews_without_verdict_are_ignored(self):
        reviews = [review("PASS", HEAD, "2026-11-30T10:00:00Z"),
                   review(None, HEAD, "2026-11-30T11:00:00Z", body="补充一句，不改结论")]
        ok, _ = decide(reviews, HEAD, {"review:pass"})
        self.assertTrue(ok)

    def test_template_line_is_not_a_verdict(self):
        template = "## 评审结论\nVERDICT: PASS | CHANGES_REQUESTED\n"
        ok, _ = decide([review(None, HEAD, "2026-11-30T11:00:00Z", body=template)], HEAD, {"review:pass"})
        self.assertFalse(ok)

    def test_bot_reviews_are_ignored(self):
        bot = review("PASS", HEAD, "2026-11-30T12:00:00Z")
        bot["user"] = {"login": "github-actions[bot]", "type": "Bot"}
        reviews = [review("CHANGES_REQUESTED", HEAD, "2026-11-30T11:00:00Z"), bot]
        ok, _ = decide(reviews, HEAD, {"review:pass"})
        self.assertFalse(ok)

    def test_bot_changes_requested_after_human_pass_is_ignored(self):
        bot = review("CHANGES_REQUESTED", HEAD, "2026-11-30T12:00:00Z")
        bot["user"] = {"login": "chatgpt-codex-connector[bot]", "type": "Bot"}
        reviews = [review("PASS", HEAD, "2026-11-30T11:00:00Z"), bot]
        ok, _ = decide(reviews, HEAD, {"review:pass"})
        self.assertTrue(ok)


if __name__ == "__main__":
    unittest.main()
