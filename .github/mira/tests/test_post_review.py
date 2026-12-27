#!/usr/bin/env python3
"""Unit tests for .github/mira/post_review.py."""

from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path
from typing import Any

MIRA_DIR = Path(__file__).resolve().parent.parent
if str(MIRA_DIR) not in sys.path:
    sys.path.insert(0, str(MIRA_DIR))

import post_review as pr  # noqa: E402


SAMPLE_DIFF = """diff --git a/app/Foo.kt b/app/Foo.kt
index 1111111..2222222 100644
--- a/app/Foo.kt
+++ b/app/Foo.kt
@@ -10,0 +11,4 @@ class Foo {
+    fun a() {
+        val x = 1
+        val y = 2
+    }
@@ -30,2 +34,0 @@ class Foo {
-    fun deletedLine1() {}
-    fun deletedLine2() {}
diff --git a/app/Removed.kt b/app/Removed.kt
deleted file mode 100644
--- a/app/Removed.kt
+++ /dev/null
@@ -1,3 +0,0 @@
-old
-code
-here
"""


class FakeGitHubClient:
    def __init__(self, *, existing_fps=None, walkthrough_id=None, review_status=201) -> None:
        self.existing_fps = set(existing_fps or [])
        self.walkthrough_id = walkthrough_id
        self.review_status = review_status
        self.reviews_posted: list[dict[str, Any]] = []
        self.walkthrough_calls: list[dict[str, Any]] = []

    def get_existing_fingerprints_and_walkthrough(self, repo: str, pr_number: int) -> tuple[set[str], int | None]:
        return set(self.existing_fps), self.walkthrough_id

    def create_review(self, repo: str, pr_number: int, commit_id: str, event: str, body: str, comments: list[dict[str, Any]]) -> tuple[int, Any]:
        self.reviews_posted.append({
            "repo": repo,
            "pr": pr_number,
            "commit_id": commit_id,
            "event": event,
            "body": body,
            "comments": comments,
        })
        return self.review_status, {}

    def upsert_walkthrough(self, repo: str, pr_number: int, body: str, existing_id: int | None) -> tuple[int, Any]:
        self.walkthrough_calls.append({"existing_id": existing_id, "body": body})
        return 200 if existing_id is not None else 201, {"id": existing_id or 999}


class PostReviewTests(unittest.TestCase):
    def test_diff_hunk_parsing_handles_deleted_and_count_zero(self) -> None:
        hunks = pr.parse_unified_diff_hunks(SAMPLE_DIFF)
        self.assertEqual(hunks, {"app/Foo.kt": [(11, 14)]})
        self.assertNotIn("app/Removed.kt", hunks)
        self.assertIsNotNone(pr.find_containing_hunk(hunks, "app/Foo.kt", 11, 13))
        self.assertIsNone(pr.find_containing_hunk(hunks, "app/Foo.kt", 11, 20))
        self.assertIsNone(pr.find_containing_hunk(hunks, "app/Removed.kt", 1, 1))

    def test_preamble_stripping_atomic_batch_and_overflow(self) -> None:
        client = FakeGitHubClient()
        raw = "DEBUG loading config...\nINFO starting review\n" + json.dumps({
            "summary": "Found 2 real issues.",
            "walkthrough": {"summary": "Refactored Foo.", "sequence_diagram": "sequenceDiagram\nA->>B: Call"},
            "reviewed_files": 2,
            "skipped_files": ["i18n/values/strings.xml"],
            "comments": [
                {
                    "path": "app/Foo.kt",
                    "line": 12,
                    "end_line": 13,
                    "severity": "blocker",
                    "category": "bug",
                    "title": "Swallowed cancellation",
                    "body": "Rethrow CancellationException.",
                    "confidence": 0.92,
                    "suggestion": "val x = 1\nval y = 2",
                },
                {
                    "path": "app/Foo.kt",
                    "line": 99,
                    "severity": "warning",
                    "category": "performance",
                    "title": "Off-diff caller issue",
                    "body": "Unbounded cache in caller.",
                    "confidence": 0.80,
                },
            ],
            "unverified_findings": [
                {
                    "path": "app/Other.kt",
                    "line": 5,
                    "severity": "suggestion",
                    "category": "bug",
                    "title": "Possible race",
                    "body": "Unverified note.",
                }
            ],
        })
        out = pr.process_review(
            client=client,
            repo="SA-San49/Hikaru",
            pr_number=42,
            base_ref="main",
            head_sha="abcdef123456",
            diff_text=SAMPLE_DIFF,
            raw_mira_output=raw,
            run_url="https://github.com/SA-San49/Hikaru/actions/runs/1",
        )
        self.assertEqual(len(client.reviews_posted), 1)
        posted = client.reviews_posted[0]
        self.assertEqual(posted["event"], "COMMENT")
        self.assertEqual(len(posted["comments"]), 1)
        c0 = posted["comments"][0]
        self.assertEqual(c0["start_line"], 12)
        self.assertEqual(c0["line"], 13)
        self.assertIn("```suggestion", c0["body"])
        self.assertIn("<!-- mira-fp:", c0["body"])
        self.assertEqual(out["overflow_count"], 1)
        wt = client.walkthrough_calls[0]["body"]
        self.assertIn(pr.WALKTHROUGH_MARKER, wt)
        self.assertIn("Off-diff caller issue", wt)
        self.assertIn("```mermaid", wt)
        self.assertIn("Worth a look (not verified", wt)

    def test_dedupe_and_sticky_patch_update(self) -> None:
        fp = pr.compute_fingerprint("app/Foo.kt", 12, "Swallowed cancellation")
        client = FakeGitHubClient(existing_fps={fp}, walkthrough_id=777)
        raw = json.dumps({
            "comments": [{
                "path": "app/Foo.kt",
                "line": 12,
                "severity": "blocker",
                "category": "bug",
                "title": "Swallowed cancellation",
                "body": "Duplicate.",
            }]
        })
        out = pr.process_review(
            client=client,
            repo="SA-San49/Hikaru",
            pr_number=42,
            base_ref="main",
            head_sha="abcdef12",
            diff_text=SAMPLE_DIFF,
            raw_mira_output=raw,
        )
        self.assertEqual(out["skipped_dupes"], 1)
        self.assertEqual(len(client.reviews_posted), 0)
        self.assertEqual(client.walkthrough_calls[0]["existing_id"], 777)
        self.assertTrue(out["walkthrough_updated"])

    def test_422_fallback_moves_inline_findings_to_walkthrough(self) -> None:
        client = FakeGitHubClient(review_status=422)
        raw = json.dumps({
            "comments": [{
                "path": "app/Foo.kt",
                "line": 12,
                "severity": "warning",
                "category": "bug",
                "title": "422 fallback test",
                "body": "Should land in walkthrough.",
            }]
        })
        out = pr.process_review(
            client=client,
            repo="SA-San49/Hikaru",
            pr_number=42,
            base_ref="main",
            head_sha="abcdef12",
            diff_text=SAMPLE_DIFF,
            raw_mira_output=raw,
        )
        self.assertTrue(out["fallback_422"])
        self.assertEqual(out["inline_posted"], 0)
        self.assertEqual(out["overflow_count"], 1)
        self.assertIn("422 fallback test", client.walkthrough_calls[0]["body"])

    def test_truncation_guard_under_65k(self) -> None:
        huge = "X" * 90000
        body = pr.build_walkthrough_body(
            verdict="✅ LGTM — No Issues Found",
            short_sha="12345678",
            counts={"blocker": 0, "warning": 0, "suggestion": 0},
            reviewed_files=1,
            skipped_files=[],
            failed_chunks=[],
            inline_posted=0,
            overflow_items=[],
            unverified_items=[],
            walkthrough_summary=huge,
            sequence_diagram="",
            summary_text="",
            proxy_stats=None,
            quota_err=None,
            auth_err=None,
            parse_err=None,
            mergeable="true",
            run_url="",
        )
        self.assertLess(len(body), 65536)
        self.assertIn("truncated", body.lower())

    def test_lgtm_merge_conflict_failed_chunks_quota_and_auth_notices(self) -> None:
        client = FakeGitHubClient()
        out = pr.process_review(
            client=client,
            repo="SA-San49/Hikaru",
            pr_number=1,
            base_ref="main",
            head_sha="12345678",
            diff_text=SAMPLE_DIFF,
            raw_mira_output=json.dumps({"reviewed_files": 3, "comments": []}),
        )
        self.assertIn("LGTM", out["verdict"])

        client2 = FakeGitHubClient()
        pr.process_review(
            client=client2,
            repo="SA-San49/Hikaru",
            pr_number=1,
            base_ref="main",
            head_sha="12345678",
            diff_text=SAMPLE_DIFF,
            raw_mira_output=json.dumps({"reviewed_files": 0, "comments": [], "failed_chunks": [{"chunk_index": 0}]}),
            mergeable="false",
        )
        wt2 = client2.walkthrough_calls[0]["body"]
        self.assertIn("Merge Conflict Notice", wt2)
        self.assertIn("chunk(s) failed", wt2)

        client3 = FakeGitHubClient()
        pr.process_review(
            client=client3,
            repo="SA-San49/Hikaru",
            pr_number=1,
            base_ref="main",
            head_sha="12345678",
            diff_text=SAMPLE_DIFF,
            raw_mira_output="",
            quota_err={"code": "insufficient_quota", "message": "Out of daily quota", "reset_hint": "00:00 UTC"},
            auth_err={"code": "api_key_expired", "remediation": "Rotate COARENA_API_KEY now."},
        )
        wt3 = client3.walkthrough_calls[0]["body"]
        self.assertIn("00:00 UTC", wt3)
        self.assertIn("api_key_expired", wt3)
        self.assertIn("Rotate COARENA_API_KEY", wt3)


    def test_quoted_git_path_and_leading_dot_preserved(self) -> None:
        diff = (
            'diff --git a/.github/workflows/ci.yml b/.github/workflows/ci.yml\n'
            '--- a/.github/workflows/ci.yml\n'
            '+++ b/.github/workflows/ci.yml\n'
            '@@ -1,0 +2,2 @@\n'
            '+name: test\n'
            '+on: push\n'
            'diff --git "a/caf\\303\\251.kt" "b/caf\\303\\251.kt"\n'
            '--- "a/caf\\303\\251.kt"\n'
            '+++ "b/caf\\303\\251.kt"\n'
            '@@ -1,0 +1,1 @@\n'
            '+val ok = true\n'
        )
        hunks = pr.parse_unified_diff_hunks(diff)
        self.assertIn(".github/workflows/ci.yml", hunks)
        self.assertIn("café.kt", hunks)
        self.assertIsNotNone(pr.find_containing_hunk(hunks, ".github/workflows/ci.yml", 2, 2))
        self.assertIsNotNone(pr.find_containing_hunk(hunks, "café.kt", 1, 1))

    def test_compact_overflow_preserves_every_finding_title(self) -> None:
        items = [
            pr.format_overflow_item(
                {"path": f"app/F{i}.kt", "start_line": i, "line": i, "severity": "warning", "category": "bug", "title": f"Finding {i}", "body": "B" * 4500, "confidence": 0.8, "suggestion": None},
                f"{i:016x}",
            )
            for i in range(1, 16)
        ]
        body = pr.build_walkthrough_body(
            verdict="🟡 Review Complete (Warnings Found)",
            short_sha="12345678",
            counts={"blocker": 0, "warning": 15, "suggestion": 0},
            reviewed_files=15,
            skipped_files=[],
            failed_chunks=[],
            inline_posted=0,
            overflow_items=items,
            unverified_items=[],
            walkthrough_summary="ok",
            sequence_diagram="",
            summary_text="",
            proxy_stats=None,
            quota_err=None,
            auth_err=None,
            parse_err=None,
            mergeable="true",
            run_url="",
        )
        for i in range(1, 16):
            self.assertIn(f"Finding {i}", body)
        self.assertLess(len(body), 65536)

if __name__ == "__main__":
    unittest.main()
