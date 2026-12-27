#!/usr/bin/env python3
"""Zero-dependency atomic GitHub PR review poster for Mira CLI JSON output.

Responsibilities:
  - Parses Mira's JSON defensively (strips accidental non-JSON CLI preamble lines).
  - Computes valid right-side inline diff coordinates from `git diff -U0 origin/<base>...HEAD`.
  - Routes valid in-hunk findings (single-line or same-hunk multi-line) to ONE
    atomic POST /repos/{owner}/{repo}/pulls/{pr}/reviews call.
  - Routes out-of-hunk, file-level, deleted-file, and 422-fallback findings into
    a sticky Walkthrough comment so nothing is silently dropped.
  - Deduplicates via deterministic HTML fingerprint markers.
  - Updates/creates ONE sticky Walkthrough comment (<!-- mira-walkthrough-marker -->)
    respecting GitHub's 65,536-char body cap (truncating cleanly under 60,000 chars).
  - Respects GitHub REST API best practices (serial calls, >= 1s spacing between
    mutations, Retry-After / x-ratelimit-remaining/reset, 3 retries on 403/429).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

WALKTHROUGH_MARKER = "<!-- mira-walkthrough-marker -->"
FP_RE = re.compile(r"<!--\s*mira-fp:([0-9a-f]{16})\s*-->")
HUNK_RE = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@")
GITHUB_API_BASE = "https://api.github.com"
GITHUB_API_VERSION = "2022-11-28"
MAX_COMMENT_CHARS = 60000

SEVERITY_BADGE = {
    "blocker": "🔴 **Blocker**",
    "critical": "🔴 **Blocker**",
    "warning": "🟡 **Warning**",
    "suggestion": "🔵 **Suggestion**",
    "info": "🔵 **Suggestion**",
    "nitpick": "⚪ **Nitpick**",
}

SEVERITY_ORDER = {
    "blocker": 0,
    "critical": 0,
    "warning": 1,
    "suggestion": 2,
    "info": 2,
    "nitpick": 3,
}


def _normalize_repo_path(path: str) -> str:
    p = (path or "").strip()
    while p.startswith("./"):
        p = p[2:]
    return p


def _decode_git_path(raw: str) -> str:
    """Decode Git C-style quoted diff paths (e.g. "b/caf\303\251.kt") to UTF-8."""
    s = raw.strip()
    if len(s) >= 2 and s[0] == '"' and s[-1] == '"':
        inner = s[1:-1]
        out = bytearray()
        i = 0
        escapes = {"n": 10, "r": 13, "t": 9, "b": 8, "f": 12, "a": 7, "v": 11, "\\": 92, '"': 34}
        while i < len(inner):
            ch = inner[i]
            if ch == "\\" and i + 1 < len(inner):
                nxt = inner[i + 1]
                if nxt in "01234567" and i + 3 < len(inner) and all(c in "01234567" for c in inner[i + 1:i + 4]):
                    out.append(int(inner[i + 1:i + 4], 8))
                    i += 4
                    continue
                if nxt in escapes:
                    out.append(escapes[nxt])
                    i += 2
                    continue
            out.extend(ch.encode("utf-8"))
            i += 1
        s = out.decode("utf-8", errors="replace")
    if s.startswith("b/"):
        s = s[2:]
    return _normalize_repo_path(s)


def compute_fingerprint(path: str, line: int | None, title: str) -> str:
    norm_path = _normalize_repo_path(path)
    norm_line = str(int(line)) if isinstance(line, int) and line > 0 else "0"
    norm_title = re.sub(r"\s+", " ", (title or "").strip().lower())
    digest = hashlib.sha256(f"{norm_path}|{norm_line}|{norm_title}".encode("utf-8")).hexdigest()
    return digest[:16]


def parse_mira_json(raw_text: str) -> tuple[dict[str, Any] | None, str | None]:
    """Decode Mira's JSON output, stripping any non-JSON preamble/log lines."""
    text = (raw_text or "").strip()
    if not text:
        return None, "Empty Mira output"
    try:
        obj = json.loads(text)
        if isinstance(obj, dict):
            return obj, None
    except json.JSONDecodeError:
        pass

    decoder = json.JSONDecoder()
    for idx, ch in enumerate(text):
        if ch == "{":
            try:
                obj, _ = decoder.raw_decode(text[idx:])
                if isinstance(obj, dict) and any(
                    k in obj for k in ("comments", "walkthrough", "summary", "reviewed_files", "findings")
                ):
                    return obj, None
            except json.JSONDecodeError:
                continue
    return None, "Could not locate valid JSON object in Mira output"


def parse_unified_diff_hunks(diff_text: str) -> dict[str, list[tuple[int, int]]]:
    """Parse `git diff -U0 --no-color` into {path: [(start_line, end_line), ...]} right-side hunks.

    Handles /dev/null deleted files (excluded) and count-0 hunks (skipped because no right-side lines exist).
    """
    hunks: dict[str, list[tuple[int, int]]] = {}
    current_path: str | None = None
    for raw_line in (diff_text or "").splitlines():
        if raw_line.startswith("diff --git "):
            current_path = None
            continue
        if raw_line.startswith("+++ "):
            target = raw_line[4:].split("\t", 1)[0].strip()
            if target == "/dev/null":
                current_path = None
            else:
                current_path = _decode_git_path(target)
            continue
        if raw_line.startswith("@@ ") and current_path:
            m = HUNK_RE.match(raw_line)
            if not m:
                continue
            start = int(m.group(1))
            count = int(m.group(2)) if m.group(2) is not None else 1
            if count <= 0 or start <= 0:
                continue
            hunks.setdefault(current_path, []).append((start, start + count - 1))
    return hunks


def get_git_diff(base_ref: str, repo_dir: str = ".") -> str:
    cmd = ["git", "-C", repo_dir, "diff", "-U0", "--no-color", f"origin/{base_ref}...HEAD"]
    res = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if res.returncode != 0:
        # Fallback to direct ref if origin/<base_ref> is already a full ref or commit
        cmd_fb = ["git", "-C", repo_dir, "diff", "-U0", "--no-color", f"{base_ref}...HEAD"]
        res = subprocess.run(cmd_fb, capture_output=True, text=True, check=False)
    return res.stdout if res.returncode == 0 else ""


def find_containing_hunk(
    hunks_by_path: dict[str, list[tuple[int, int]]],
    path: str,
    start_line: int | None,
    end_line: int | None,
) -> tuple[int, int] | None:
    norm = _normalize_repo_path(path)
    file_hunks = hunks_by_path.get(norm)
    if not file_hunks or not end_line or end_line <= 0:
        return None
    s = start_line if (start_line and start_line > 0) else end_line
    if s > end_line:
        s, end_line = end_line, s
    for h_start, h_end in file_hunks:
        if h_start <= s <= h_end and h_start <= end_line <= h_end:
            return (h_start, h_end)
    return None


def _norm_finding(raw: dict[str, Any]) -> dict[str, Any]:
    path = _normalize_repo_path(str(raw.get("path") or raw.get("file") or ""))

    def _to_int(v: Any) -> int | None:
        try:
            n = int(v)
            return n if n > 0 else None
        except (TypeError, ValueError):
            return None

    # Mira ReviewComment uses `line` (primary/start or single line) and optional `end_line`.
    raw_line = _to_int(raw.get("line"))
    raw_start = _to_int(raw.get("start_line"))
    raw_end = _to_int(raw.get("end_line"))

    if raw_start is not None and raw_line is not None and raw_line >= raw_start:
        start_line, end_line = raw_start, raw_line
    elif raw_line is not None and raw_end is not None and raw_end > raw_line:
        start_line, end_line = raw_line, raw_end
    elif raw_line is not None:
        start_line, end_line = raw_line, raw_line
    elif raw_end is not None:
        start_line, end_line = raw_end, raw_end
    else:
        start_line, end_line = None, None

    sev_raw = str(raw.get("severity") or "suggestion").strip().lower()
    if sev_raw == "critical":
        sev_raw = "blocker"
    elif sev_raw == "info":
        sev_raw = "suggestion"
    if sev_raw not in SEVERITY_BADGE:
        sev_raw = "suggestion"

    conf = raw.get("confidence")
    try:
        conf_f = float(conf) if conf is not None else None
    except (TypeError, ValueError):
        conf_f = None

    title = str(raw.get("title") or "").strip()
    body = str(raw.get("body") or raw.get("message") or raw.get("comment") or "").strip()
    if not title:
        title = (body.splitlines()[0][:80] if body else "Review finding").strip()
    suggestion = raw.get("suggestion")
    suggestion_s = str(suggestion) if isinstance(suggestion, str) and suggestion.strip() else None

    return {
        "path": path,
        "start_line": start_line,
        "line": end_line,
        "severity": sev_raw,
        "category": str(raw.get("category") or "bug").strip().lower(),
        "title": title,
        "body": body,
        "confidence": conf_f,
        "suggestion": suggestion_s,
        "reason": str(raw.get("reason") or "").strip(),
    }


def format_inline_comment(f: dict[str, Any], fp: str) -> str:
    badge = SEVERITY_BADGE.get(f["severity"], "🔵 **Suggestion**")
    meta = [badge, f"`{f['category']}`"]
    if f["confidence"] is not None:
        meta.append(f"confidence `{f['confidence']:.2f}`")
    lines = [
        " · ".join(meta),
        "",
        f"**{f['title']}**",
        "",
    ]
    if f["body"]:
        lines.append(f["body"])
    if f["suggestion"]:
        lines.extend([
            "",
            "```suggestion",
            f["suggestion"].rstrip("\n"),
            "```",
        ])
    lines.extend(["", f"<!-- mira-fp:{fp} -->"])
    return "\n".join(lines)


def format_overflow_compact(f: dict[str, Any], fp: str, marker_prefix: str = "mira-fp") -> str:
    badge = SEVERITY_BADGE.get(f["severity"], "🔵 **Suggestion**")
    loc = f"`{f['path']}`" if f["path"] else "`(general)`"
    if f["line"]:
        loc = f"`{f['path']}:{f['start_line']}-{f['line']}`" if f["start_line"] and f["start_line"] != f["line"] else f"`{f['path']}:{f['line']}`"
    conf = f" · `{f['confidence']:.2f}`" if f["confidence"] is not None else ""
    return f"- {badge} `{f['category']}`{conf} — {loc}: **{f['title']}** <!-- {marker_prefix}:{fp} -->"


def format_overflow_item(f: dict[str, Any], fp: str, marker_prefix: str = "mira-fp") -> str:
    badge = SEVERITY_BADGE.get(f["severity"], "🔵 **Suggestion**")
    loc = f"`{f['path']}`" if f["path"] else "`(general)`"
    if f["line"]:
        loc = f"`{f['path']}:{f['start_line']}-{f['line']}`" if f["start_line"] and f["start_line"] != f["line"] else f"`{f['path']}:{f['line']}`"
    conf = f" · `{f['confidence']:.2f}`" if f["confidence"] is not None else ""
    parts = [f"- {badge} `{f['category']}`{conf} — {loc}: **{f['title']}**"]
    if f["body"]:
        parts.append(f"  \n  {f['body'].replace(chr(10), chr(10) + '  ')}")
    if f["suggestion"]:
        parts.append("  \n  ```kotlin\n  " + f["suggestion"].rstrip("\n").replace("\n", "\n  ") + "\n  ```")
    parts.append(f"  <!-- {marker_prefix}:{fp} -->")
    return "\n".join(parts)


class GitHubClient:
    def __init__(self, token: str, api_base: str = GITHUB_API_BASE, min_mutation_gap: float = 1.0) -> None:
        self.token = token
        self.api_base = api_base.rstrip("/")
        self.min_mutation_gap = max(0.0, float(min_mutation_gap))
        self._last_mutation_t = 0.0

    def _request(
        self,
        method: str,
        path_or_url: str,
        payload: dict[str, Any] | None = None,
    ) -> tuple[int, Any, Any, str]:
        url = path_or_url if path_or_url.startswith("http") else f"{self.api_base}{path_or_url}"
        is_mutation = method.upper() in ("POST", "PATCH", "PUT", "DELETE")
        data = json.dumps(payload).encode("utf-8") if payload is not None else None

        for attempt in range(4):
            if is_mutation and self._last_mutation_t > 0.0:
                gap = self.min_mutation_gap - (time.monotonic() - self._last_mutation_t)
                if gap > 0:
                    time.sleep(gap)
            headers = {
                "Authorization": f"Bearer {self.token}",
                "Accept": "application/vnd.github+json",
                "X-GitHub-Api-Version": GITHUB_API_VERSION,
                "User-Agent": "Hikaru-Mira-Review",
            }
            if data is not None:
                headers["Content-Type"] = "application/json"

            req = urllib.request.Request(url, data=data, headers=headers, method=method.upper())
            try:
                with urllib.request.urlopen(req, timeout=30) as resp:
                    if is_mutation:
                        self._last_mutation_t = time.monotonic()
                    raw = resp.read().decode("utf-8", errors="replace")
                    parsed = json.loads(raw) if raw.strip() else None
                    link = resp.headers.get("Link", "")
                    remaining = resp.headers.get("x-ratelimit-remaining")
                    if remaining == "0" and attempt == 0:
                        reset_ts = resp.headers.get("x-ratelimit-reset")
                        if reset_ts and reset_ts.isdigit():
                            wait = max(0.0, min(60.0, float(reset_ts) - time.time() + 1.0))
                            if wait > 0:
                                time.sleep(wait)
                    return resp.status, parsed, resp.headers, link
            except urllib.error.HTTPError as err:
                if is_mutation:
                    self._last_mutation_t = time.monotonic()
                raw = err.read().decode("utf-8", errors="replace")
                try:
                    parsed = json.loads(raw) if raw.strip() else None
                except json.JSONDecodeError:
                    parsed = {"message": raw[:400]}
                if err.code in (403, 429) and attempt < 3:
                    retry_after = err.headers.get("Retry-After")
                    wait = 2.0 ** (attempt + 1)
                    if retry_after:
                        try:
                            wait = max(0.5, float(retry_after))
                        except ValueError:
                            pass
                    elif err.headers.get("x-ratelimit-remaining") == "0":
                        reset_ts = err.headers.get("x-ratelimit-reset")
                        if reset_ts and reset_ts.isdigit():
                            wait = max(1.0, float(reset_ts) - time.time() + 1.0)
                    time.sleep(min(60.0, wait))
                    continue
                return err.code, parsed, err.headers, err.headers.get("Link", "")
            except (urllib.error.URLError, TimeoutError, OSError) as exc:
                # Only retry idempotent reads on ambiguous network failures to avoid duplicate reviews/comments.
                if not is_mutation and attempt < 3:
                    time.sleep(min(15.0, 2.0 ** attempt))
                    continue
                return 0, {"message": f"Network error: {type(exc).__name__}"}, {}, ""
        return 0, {"message": "Exhausted retries"}, {}, ""

    def list_paginated(self, path: str) -> list[dict[str, Any]]:
        results: list[dict[str, Any]] = []
        next_url: str | None = f"{path}{'&' if '?' in path else '?'}per_page=100"
        for _ in range(20):
            if not next_url:
                break
            status, body, _hdrs, link = self._request("GET", next_url)
            if status != 200 or not isinstance(body, list):
                raise RuntimeError(f"Incomplete GitHub pagination for {path} (HTTP {status})")
            results.extend(item for item in body if isinstance(item, dict))
            m = re.search(r'<([^>]+)>;\s*rel="next"', link or "")
            next_url = m.group(1) if m else None
        if next_url:
            raise RuntimeError(f"GitHub pagination cap exceeded for {path}")
        return results

    def _is_trusted_bot_comment(self, comment: dict[str, Any]) -> bool:
        user = comment.get("user")
        if not isinstance(user, dict):
            return False
        login = str(user.get("login") or "").strip().lower()
        allowed = {os.environ.get("MIRA_BOT_LOGIN", "github-actions[bot]").strip().lower(), "github-actions[bot]"}
        return login in allowed

    def get_existing_fingerprints_and_walkthrough(self, repo: str, pr_number: int) -> tuple[set[str], int | None]:
        # Only collect durable inline fingerprints from trusted bot inline comments (never from the replaceable walkthrough).
        fps: set[str] = set()
        walkthrough_id: int | None = None
        for c in self.list_paginated(f"/repos/{repo}/pulls/{pr_number}/comments"):
            if not self._is_trusted_bot_comment(c):
                continue
            for fp in FP_RE.findall(str(c.get("body") or "")):
                fps.add(fp)
        for c in self.list_paginated(f"/repos/{repo}/issues/{pr_number}/comments"):
            if not self._is_trusted_bot_comment(c):
                continue
            body = str(c.get("body") or "")
            if WALKTHROUGH_MARKER in body and isinstance(c.get("id"), int):
                walkthrough_id = c["id"]
        return fps, walkthrough_id

    def create_review(
        self,
        repo: str,
        pr_number: int,
        commit_id: str,
        event: str,
        body: str,
        comments: list[dict[str, Any]],
    ) -> tuple[int, Any]:
        payload: dict[str, Any] = {
            "event": event,
            "body": body,
            "comments": comments,
        }
        if commit_id:
            payload["commit_id"] = commit_id
        status, resp, _h, _l = self._request("POST", f"/repos/{repo}/pulls/{pr_number}/reviews", payload)
        return status, resp

    def upsert_walkthrough(self, repo: str, pr_number: int, body: str, existing_id: int | None) -> tuple[int, Any]:
        if existing_id is not None:
            status, resp, _h, _l = self._request("PATCH", f"/repos/{repo}/issues/comments/{existing_id}", {"body": body})
            if status in (200, 201):
                return status, resp
        status, resp, _h, _l = self._request("POST", f"/repos/{repo}/issues/{pr_number}/comments", {"body": body})
        return status, resp


def load_optional_json(path: str | None) -> dict[str, Any] | None:
    if not path:
        return None
    p = Path(path)
    if not p.is_file():
        return None
    try:
        data = json.loads(p.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else None
    except Exception:
        return None


def _compute_verdict(
    counts: dict[str, int],
    *,
    quota_err: dict[str, Any] | None,
    auth_err: dict[str, Any] | None,
    parse_err: str | None,
    mira_exit: int,
    failed_chunks: list[Any],
    mergeable: str,
) -> str:
    if auth_err:
        return "🔑 Auth / Terms Error"
    if quota_err:
        return "⏳ Daily Quota Exhausted"
    if parse_err and mira_exit not in (0, 1):
        return "⚠️ Review Incomplete (CLI Error)"
    if parse_err:
        return "⚠️ Review Incomplete"
    if mergeable == "false" and sum(counts.values()) == 0:
        return "⚠️ Merge Conflicts — Rebase Required"
    if failed_chunks and counts["blocker"] == 0:
        return "⚠️ Partial Review (Some Chunks Failed)"
    if counts["blocker"] > 0:
        return "🔴 Changes Recommended (Blockers Found)"
    if counts["warning"] > 0:
        return "🟡 Review Complete (Warnings Found)"
    if counts["suggestion"] > 0:
        return "🔵 Review Complete (Suggestions Only)"
    return "✅ LGTM — No Issues Found"


def build_walkthrough_body(
    *,
    verdict: str,
    short_sha: str,
    counts: dict[str, int],
    reviewed_files: int,
    skipped_files: list[str],
    failed_chunks: list[Any],
    inline_posted: int,
    overflow_items: list[str],
    unverified_items: list[str],
    walkthrough_summary: str,
    sequence_diagram: str,
    summary_text: str,
    proxy_stats: dict[str, Any] | None,
    quota_err: dict[str, Any] | None,
    auth_err: dict[str, Any] | None,
    parse_err: str | None,
    mergeable: str,
    run_url: str,
    max_chars: int = MAX_COMMENT_CHARS,
) -> str:
    header_parts = [
        WALKTHROUGH_MARKER,
        "## Mira AI Code Review",
        "",
        f"**Verdict:** {verdict}",
        "",
    ]

    # Honest operational notices (highest priority — never truncated)
    notices: list[str] = []
    if auth_err:
        code = auth_err.get("code", "auth_error")
        rem = auth_err.get("remediation", "Rotate COARENA_API_KEY in GitHub Actions Secrets.")
        notices.append(f"> **🔑 Coarena Auth / Terms Notice (`{code}`):** {rem}")
    if quota_err:
        reset_hint = quota_err.get("resets_at") or quota_err.get("reset_hint") or "00:00 UTC"
        msg = quota_err.get("message") or "Daily Coarena free-tier quota exhausted."
        li = quota_err.get("limit_increase")
        extra = f" (limit increase: {li})" if li else ""
        notices.append(f"> **⏳ Coarena Quota Notice:** {msg} Resets at **{reset_hint}**{extra}.")
    if mergeable == "false":
        notices.append("> **⚠️ Merge Conflict Notice:** This PR currently has merge conflicts with the base branch. Rebase/resolve conflicts and re-run for a complete diff review (mitigating Mira #253).")
    if failed_chunks:
        notices.append(f"> **⚠️ Incomplete Coverage:** {len(failed_chunks)} review chunk(s) failed or returned no structured result.")
    if parse_err and not auth_err and not quota_err:
        notices.append(f"> **⚠️ Output Notice:** {parse_err}")

    if notices:
        header_parts.extend(notices)
        header_parts.append("")

    # Compact metrics table
    stats_line = "—"
    if proxy_stats:
        stats_line = (
            f"{proxy_stats.get('calls', 0)} calls · "
            f"peak `{proxy_stats.get('peak_inflight', 0)}` in-flight · "
            f"{proxy_stats.get('retries', 0)} retries · "
            f"{proxy_stats.get('status_429', 0)} 429s · "
            f"{proxy_stats.get('total_tokens', 0):,} tok"
        )
    header_parts.extend([
        "| Metric | Value |",
        "| --- | --- |",
        f"| Model | `gpt-6-2-sol` (`high` reasoning) via Coarena |",
        f"| Commit | `{short_sha}` |",
        f"| Files Reviewed | `{reviewed_files}` (skipped: `{len(skipped_files)}`) |",
        f"| Findings | 🔴 `{counts['blocker']}` blocker · 🟡 `{counts['warning']}` warning · 🔵 `{counts['suggestion']}` suggestion (`{inline_posted}` inline, `{len(overflow_items)}` in walkthrough) |",
        f"| Proxy Telemetry | {stats_line} |",
        "",
    ])

    footer = (
        "\n---\n"
        f"*Automated review by [Mira](https://github.com/miracodeai/mira)"
        + (f" · [Workflow Run]({run_url})" if run_url else "")
        + " · Trigger manually on merged repos with `/mira review`.*"
    )

    # Prioritized optional sections (lowest priority dropped/truncated first)
    sections: list[tuple[str, str]] = []
    if overflow_items:
        full_ov = "\n\n".join(overflow_items)
        if len(full_ov) > max(4000, max_chars // 2):
            compact_ov = []
            for item in overflow_items:
                first_line = item.splitlines()[0].rstrip()
                m_fp = re.search(r"<!--\s*(?:mira-fp|mira-unverified-fp):[0-9a-f]{16}\s*-->", item)
                marker = f" {m_fp.group(0)}" if m_fp else ""
                compact_ov.append(first_line + (marker if marker and marker.strip() not in first_line else ""))
            full_ov = "\n".join(compact_ov) + "\n\n*(Full finding details available in the workflow diagnostic artifacts.)*"
        sections.append(("overflow", "### Additional Findings (Off-diff / File-level / Fallback)\n\n" + full_ov))
    prose = walkthrough_summary or summary_text
    if prose:
        sections.append(("walkthrough", "### Walkthrough\n\n" + prose.strip()))
    if sequence_diagram:
        diag = sequence_diagram.strip()
        if not diag.startswith("```"):
            diag = f"```mermaid\n{diag}\n```"
        sections.append(("diagram", "### Sequence Diagram\n\n" + diag))
    if unverified_items:
        sections.append((
            "unverified",
            "<details>\n<summary>Worth a look (not verified — "
            f"{len(unverified_items)})</summary>\n\n"
            + "\n\n".join(unverified_items)
            + "\n</details>",
        ))
    if skipped_files:
        preview = "\n".join(f"- `{p}`" for p in skipped_files[:50])
        if len(skipped_files) > 50:
            preview += f"\n- ... and {len(skipped_files) - 50} more"
        sections.append((
            "skipped",
            f"<details>\n<summary>Skipped files ({len(skipped_files)})</summary>\n\n{preview}\n</details>",
        ))

    core = "\n".join(header_parts)
    budget = max_chars - len(core) - len(footer) - 200
    kept: list[str] = []
    truncated = False
    for _name, content in sections:
        block = content + "\n\n"
        if len(block) <= budget:
            kept.append(block)
            budget -= len(block)
        elif budget > 300:
            kept.append(block[: budget - 80].rstrip() + "\n\n*(Section truncated to fit GitHub comment limit.)*\n\n")
            budget = 0
            truncated = True
            break
        else:
            truncated = True
            break

    body = core + "".join(kept)
    if truncated:
        body += "\n> *Note: Some lower-priority sections were truncated to stay under GitHub's 65,536-character comment limit.*\n"
    body += footer
    if len(body) > max_chars:
        body = body[: max_chars - 120].rstrip() + "\n\n*(Truncated to fit GitHub comment limit.)*\n" + footer
    return body[:65000]


def write_step_summary(verdict: str, counts: dict[str, int], inline_posted: int, overflow_count: int, run_url: str, quota_err: dict[str, Any] | None, auth_err: dict[str, Any] | None) -> None:
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if not summary_path:
        return
    lines = [
        "### Mira AI Code Review Summary",
        f"- **Verdict:** {verdict}",
        f"- **Findings:** {counts['blocker']} blocker, {counts['warning']} warning, {counts['suggestion']} suggestion ({inline_posted} inline, {overflow_count} in walkthrough)",
    ]
    if auth_err:
        lines.append(f"- **Auth notice:** `{auth_err.get('code')}` — {auth_err.get('remediation')}")
    if quota_err:
        lines.append(f"- **Quota notice:** Resets at `{quota_err.get('resets_at') or quota_err.get('reset_hint') or '00:00 UTC'}`")
    if run_url:
        lines.append(f"- **Run:** {run_url}")
    try:
        with open(summary_path, "a", encoding="utf-8") as fh:
            fh.write("\n".join(lines) + "\n")
    except OSError:
        pass


def process_review(
    *,
    client: GitHubClient,
    repo: str,
    pr_number: int,
    base_ref: str,
    head_sha: str,
    diff_text: str,
    raw_mira_output: str,
    mira_exit: int = 0,
    mergeable: str = "unknown",
    proxy_stats: dict[str, Any] | None = None,
    quota_err: dict[str, Any] | None = None,
    auth_err: dict[str, Any] | None = None,
    run_url: str = "",
    request_changes_on_blocker: bool = False,
) -> dict[str, Any]:
    parsed, parse_err = parse_mira_json(raw_mira_output) if raw_mira_output.strip() else (None, "No Mira JSON output produced")
    if (quota_err or auth_err) and not parsed:
        parse_err = None

    raw_comments: list[dict[str, Any]] = []
    walkthrough_summary = ""
    sequence_diagram = ""
    summary_text = ""
    reviewed_files = 0
    skipped_files: list[str] = []
    failed_chunks: list[Any] = []
    raw_unverified: list[dict[str, Any]] = []

    if parsed:
        c_list = parsed.get("comments")
        if not isinstance(c_list, list):
            c_list = parsed.get("findings") if isinstance(parsed.get("findings"), list) else []
        raw_comments = [x for x in c_list if isinstance(x, dict)]
        summary_text = str(parsed.get("summary") or "").strip()
        wt = parsed.get("walkthrough")
        if isinstance(wt, dict):
            walkthrough_summary = str(wt.get("summary") or "").strip()
            sequence_diagram = str(wt.get("sequence_diagram") or "").strip()
        elif isinstance(wt, str):
            walkthrough_summary = wt.strip()
        try:
            reviewed_files = int(parsed.get("reviewed_files") or 0)
        except (TypeError, ValueError):
            reviewed_files = 0
        sf = parsed.get("skipped_files")
        if isinstance(sf, list):
            skipped_files = [str(x) for x in sf]
        fc = parsed.get("failed_chunks")
        if isinstance(fc, list):
            failed_chunks = fc
        uv = parsed.get("unverified_findings")
        if isinstance(uv, list):
            raw_unverified = [x for x in uv if isinstance(x, dict)]

    findings = [_norm_finding(r) for r in raw_comments]
    findings.sort(key=lambda f: (SEVERITY_ORDER.get(f["severity"], 9), f["path"], f["line"] or 0))

    counts = {"blocker": 0, "warning": 0, "suggestion": 0}
    for f in findings:
        key = f["severity"] if f["severity"] in counts else "suggestion"
        counts[key] += 1

    existing_fps, walkthrough_id = client.get_existing_fingerprints_and_walkthrough(repo, pr_number)
    hunks = parse_unified_diff_hunks(diff_text)

    inline_comments: list[dict[str, Any]] = []
    inline_fallback_records: list[tuple[dict[str, Any], str]] = []
    overflow_items: list[str] = []
    skipped_dupes = 0

    for f in findings:
        fp = compute_fingerprint(f["path"], f["line"], f["title"])
        if fp in existing_fps:
            skipped_dupes += 1
            continue
        existing_fps.add(fp)
        containing = find_containing_hunk(hunks, f["path"], f["start_line"], f["line"]) if f["path"] else None
        if containing is not None and f["line"] is not None:
            comment_obj: dict[str, Any] = {
                "path": f["path"],
                "line": f["line"],
                "side": "RIGHT",
                "body": format_inline_comment(f, fp),
            }
            if f["start_line"] is not None and f["start_line"] < f["line"]:
                comment_obj["start_line"] = f["start_line"]
                comment_obj["start_side"] = "RIGHT"
            inline_comments.append(comment_obj)
            inline_fallback_records.append((f, fp))
        else:
            overflow_items.append(format_overflow_item(f, fp))

    unverified_items: list[str] = []
    for uv in raw_unverified[:10]:
        nf = _norm_finding(uv)
        fp = compute_fingerprint(nf["path"], nf["line"], nf["title"])
        unverified_items.append(format_overflow_item(nf, fp, marker_prefix="mira-unverified-fp"))

    inline_posted = 0
    fallback_422 = False
    if inline_comments:
        event = "REQUEST_CHANGES" if (request_changes_on_blocker and counts["blocker"] > 0) else "COMMENT"
        review_status, _resp = client.create_review(
            repo=repo,
            pr_number=pr_number,
            commit_id=head_sha,
            event=event,
            body=f"Mira automated review posted {len(inline_comments)} inline finding(s).",
            comments=inline_comments,
        )
        if review_status in (200, 201):
            inline_posted = len(inline_comments)
        elif review_status == 422:
            fallback_422 = True
            for f, fp in inline_fallback_records:
                overflow_items.append(format_overflow_item(f, fp))
        else:
            # Non-422 failure: keep findings visible in walkthrough rather than dropping them.
            for f, fp in inline_fallback_records:
                overflow_items.append(format_overflow_item(f, fp))

    verdict = _compute_verdict(
        counts,
        quota_err=quota_err,
        auth_err=auth_err,
        parse_err=parse_err,
        mira_exit=mira_exit,
        failed_chunks=failed_chunks,
        mergeable=mergeable,
    )
    walkthrough_body = build_walkthrough_body(
        verdict=verdict,
        short_sha=(head_sha[:8] if head_sha else "unknown"),
        counts=counts,
        reviewed_files=reviewed_files,
        skipped_files=skipped_files,
        failed_chunks=failed_chunks,
        inline_posted=inline_posted,
        overflow_items=overflow_items,
        unverified_items=unverified_items,
        walkthrough_summary=walkthrough_summary,
        sequence_diagram=sequence_diagram,
        summary_text=summary_text,
        proxy_stats=proxy_stats,
        quota_err=quota_err,
        auth_err=auth_err,
        parse_err=parse_err,
        mergeable=mergeable,
        run_url=run_url,
    )
    wt_status, _wt_resp = client.upsert_walkthrough(repo, pr_number, walkthrough_body, walkthrough_id)
    write_step_summary(verdict, counts, inline_posted, len(overflow_items), run_url, quota_err, auth_err)

    return {
        "verdict": verdict,
        "counts": counts,
        "inline_posted": inline_posted,
        "overflow_count": len(overflow_items),
        "skipped_dupes": skipped_dupes,
        "fallback_422": fallback_422,
        "walkthrough_status": wt_status,
        "walkthrough_updated": walkthrough_id is not None,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Post Mira JSON review findings atomically to a GitHub PR.")
    parser.add_argument("--repo", required=True, help="owner/repo")
    parser.add_argument("--pr", required=True, type=int, help="PR number")
    parser.add_argument("--base-ref", required=True, help="PR base branch name")
    parser.add_argument("--head-sha", required=True, help="PR head commit SHA")
    parser.add_argument("--result-file", default="/tmp/mira-result.json")
    parser.add_argument("--mira-exit", type=int, default=0)
    parser.add_argument("--repo-dir", default=".")
    parser.add_argument("--mergeable", default="unknown")
    parser.add_argument("--stats-file", default="/tmp/coarena-proxy-stats.json")
    parser.add_argument("--quota-sentinel", default="/tmp/coarena-quota-exhausted.json")
    parser.add_argument("--auth-sentinel", default="/tmp/coarena-auth-error.json")
    parser.add_argument("--run-url", default="")
    args = parser.parse_args(argv)

    token = os.environ.get("GITHUB_TOKEN", "")
    if not token:
        print("ERROR: GITHUB_TOKEN is required.", file=sys.stderr)
        return 1

    raw_output = ""
    rf = Path(args.result_file)
    if rf.is_file():
        raw_output = rf.read_text(encoding="utf-8", errors="replace")

    diff_text = get_git_diff(args.base_ref, args.repo_dir)
    client = GitHubClient(token=token)
    outcome = process_review(
        client=client,
        repo=args.repo,
        pr_number=args.pr,
        base_ref=args.base_ref,
        head_sha=args.head_sha,
        diff_text=diff_text,
        raw_mira_output=raw_output,
        mira_exit=args.mira_exit,
        mergeable=str(args.mergeable).lower(),
        proxy_stats=load_optional_json(args.stats_file),
        quota_err=load_optional_json(args.quota_sentinel),
        auth_err=load_optional_json(args.auth_sentinel),
        run_url=args.run_url,
        request_changes_on_blocker=os.environ.get("MIRA_REQUEST_CHANGES_ON_BLOCKER", "").lower() == "true",
    )
    print(json.dumps(outcome, indent=2))
    wt_status = outcome.get("walkthrough_status")
    if wt_status not in (200, 201):
        print(f"ERROR: Sticky walkthrough publication failed (HTTP {wt_status}).", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
