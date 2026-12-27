#!/usr/bin/env python3
"""Zero-dependency local rate-limit, auth-isolation, and resilience proxy for Coarena.

Isolates COARENA_API_KEY from the Mira container:
  - Mira talks to http://127.0.0.1:18080/v1 using an ephemeral MIRA_PROXY_TOKEN.
  - This proxy validates MIRA_PROXY_TOKEN with hmac.compare_digest, strips it,
    and injects Authorization: Bearer $COARENA_API_KEY upstream.
  - Enforces Coarena's hard concurrency cap (default 1, clamped 1..2) and
    sliding-window RPM ceiling (default 24 RPM, >= 2.5s spacing).
  - Handles Coarena's HTTP-200 newline padding for slow non-streaming calls and
    routes body-embedded errors through retry or circuit-breaker paths.
  - Writes sanitized telemetry only (never API keys, tokens, or prompts).
"""

from __future__ import annotations

import argparse
import collections
import email.utils
import hmac
import http.client
import http.server
import json
import os
import random
import signal
import socket
import ssl
import sys
import tempfile
import threading
import time
import urllib.parse
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 18080
DEFAULT_BASE_URL = "https://coarena.ai/api/v1"
DEFAULT_MAX_CONCURRENT = 1
DEFAULT_MAX_RPM = 24
DEFAULT_MIN_SPACING_SEC = 2.5
DEFAULT_MAX_TOKENS = 12288
DEFAULT_UPSTREAM_TIMEOUT = 360.0
DEFAULT_STATS_PATH = "/tmp/coarena-proxy-stats.json"
DEFAULT_QUOTA_SENTINEL = "/tmp/coarena-quota-exhausted.json"
DEFAULT_AUTH_SENTINEL = "/tmp/coarena-auth-error.json"

RATE_LIMIT_BACKOFF_SECS = (5.0, 12.0, 25.0, 45.0, 65.0)
TRANSIENT_BACKOFF_SECS = (4.0, 10.0, 22.0)

HOP_BY_HOP_HEADERS = frozenset({
    "connection",
    "keep-alive",
    "proxy-authenticate",
    "proxy-authorization",
    "te",
    "trailers",
    "transfer-encoding",
    "upgrade",
})

AUTH_ERROR_CODES = frozenset({
    "invalid_api_key",
    "api_key_revoked",
    "api_key_expired",
    "api_keys_disabled",
    "conflicting_credentials",
    "model_api_terms_required",
    "insufficient_scope",
    "account_blocked",
    "account_withdrawn",
    "region_not_supported",
    "payment_required",
})

QUOTA_ERROR_CODES = frozenset({
    "insufficient_quota",
})

RATE_LIMIT_ERROR_CODES = frozenset({
    "rate_limit_exceeded",
    "concurrency_limit_exceeded",
})

TRANSIENT_ERROR_CODES = frozenset({
    "request_timeout",
    "upstream_timeout",
    "upstream_error",
    "upstream_capacity",
    "server_busy",
    "server_draining",
    "model_unavailable",
    "quota_unavailable",
})

AUTH_REMEDIATION = {
    "invalid_api_key": "Verify COARENA_API_KEY in GitHub Actions Secrets matches an active Coarena key.",
    "api_key_revoked": "Your Coarena API key was revoked. Rotate COARENA_API_KEY in GitHub Actions Secrets.",
    "api_key_expired": "Your Coarena API key expired (keys expire after 30/90/365 days). Generate a new key and update COARENA_API_KEY.",
    "api_keys_disabled": "API keys are disabled on this Coarena account. Re-enable them in Coarena settings.",
    "model_api_terms_required": "Accept Coarena's Model API terms once in the Coarena dashboard, then re-run.",
    "insufficient_scope": "Regenerate COARENA_API_KEY with inference:write (and inference:read for /limits pre-flight).",
    "payment_required": "Ensure only free-tier models (e.g. gpt-6-2-sol) are configured, or add billing on Coarena.",
    "account_blocked": "Your Coarena account is blocked. Check Coarena dashboard status.",
    "account_withdrawn": "Your Coarena account has been withdrawn.",
    "region_not_supported": "This runner region is not supported by Coarena Model API.",
    "conflicting_credentials": "Conflicting auth credentials sent to Coarena.",
}


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def atomic_write_json(path: str, data: dict[str, Any]) -> None:
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=".mira-tmp-", dir=str(target.parent))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            json.dump(data, fh, indent=2, sort_keys=True)
            fh.write("\n")
        os.replace(tmp_name, target)
    except Exception:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def normalize_v1_path(path_and_query: str) -> str:
    parsed = urllib.parse.urlsplit(path_and_query)
    path = parsed.path or "/"
    while path.startswith("/v1/v1/"):
        path = path[3:]
    if path == "/v1/v1":
        path = "/v1"
    if not path.startswith("/v1"):
        path = "/v1" + (path if path.startswith("/") else "/" + path)
    return urllib.parse.urlunsplit(("", "", path, parsed.query, ""))


def build_upstream_target(base_url: str, v1_path_and_query: str) -> tuple[str, str, int, str]:
    """Return (scheme, host, port, full_path_with_query) without duplicating /v1."""
    base = urllib.parse.urlsplit(base_url.rstrip("/"))
    scheme = (base.scheme or "https").lower()
    if scheme not in ("http", "https") or not base.hostname:
        raise ValueError(f"Unsupported COARENA_BASE_URL: {base_url!r}")
    port = base.port or (443 if scheme == "https" else 80)
    base_path = base.path.rstrip("/")
    req = urllib.parse.urlsplit(v1_path_and_query)
    rel_path = req.path
    if base_path.endswith("/v1") and rel_path.startswith("/v1"):
        rel_path = rel_path[3:] or "/"
    if not rel_path.startswith("/"):
        rel_path = "/" + rel_path
    full_path = (base_path + rel_path) if base_path else rel_path
    if req.query:
        full_path = f"{full_path}?{req.query}"
    return scheme, base.hostname, port, full_path


def parse_retry_after(value: str | None) -> float | None:
    if not value:
        return None
    val = value.strip()
    if not val:
        return None
    try:
        secs = float(val)
        return max(0.0, secs)
    except ValueError:
        pass
    try:
        dt = email.utils.parsedate_to_datetime(val)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=timezone.utc)
        delta = (dt - datetime.now(timezone.utc)).total_seconds()
        return max(0.0, delta)
    except Exception:
        return None


def jitter(seconds: float, frac: float = 0.2) -> float:
    if seconds <= 0:
        return 0.0
    factor = 1.0 + random.uniform(-frac, frac)
    return max(0.05, seconds * factor)


def extract_error_info(payload: Any) -> tuple[str | None, str | None, dict[str, Any]]:
    """Extract (code, message, raw_error_dict) from an OpenAI/Coarena JSON body."""
    if not isinstance(payload, dict):
        return None, None, {}
    err = payload.get("error")
    if not isinstance(err, dict):
        return None, None, {}
    code = err.get("code") or err.get("type")
    if code is not None:
        code = str(code).strip().lower()
    msg = err.get("message")
    msg_s = str(msg).strip() if msg is not None else None
    return code or None, msg_s, err


def clamp_token_fields(body_bytes: bytes, path: str, max_tokens_cap: int) -> tuple[bytes, bool]:
    """Ensure max_tokens / max_completion_tokens <= cap and set max_tokens if omitted."""
    if not body_bytes:
        return body_bytes, False
    try:
        obj = json.loads(body_bytes.decode("utf-8"))
    except Exception:
        return body_bytes, False
    if not isinstance(obj, dict):
        return body_bytes, False

    is_stream = bool(obj.get("stream") is True)
    clean_path = urllib.parse.urlsplit(path).path.rstrip("/")
    is_completion = clean_path.endswith("/chat/completions") or clean_path.endswith("/completions")

    changed = False
    has_any = False
    for key in ("max_tokens", "max_completion_tokens"):
        if key in obj and obj[key] is not None:
            has_any = True
            try:
                val = int(obj[key])
                if val > max_tokens_cap or val <= 0:
                    obj[key] = max_tokens_cap
                    changed = True
            except (TypeError, ValueError):
                obj[key] = max_tokens_cap
                changed = True

    if is_completion and not has_any:
        obj["max_tokens"] = max_tokens_cap
        changed = True

    if not changed:
        return body_bytes, is_stream
    return json.dumps(obj, separators=(",", ":")).encode("utf-8"), is_stream


def _auth_remediation(code: str | None) -> str:
    if code and code in AUTH_REMEDIATION:
        return AUTH_REMEDIATION[code]
    return "Verify COARENA_API_KEY in GitHub Actions Secrets, its scopes (inference:write, inference:read), expiry, and Model API terms acceptance."


def _error_json_bytes(code: str, message: str, err_type: str = "proxy_error") -> bytes:
    return json.dumps({
        "error": {
            "message": message,
            "type": err_type,
            "code": code,
        }
    }).encode("utf-8")


class ProxyConfig:
    def __init__(
        self,
        *,
        host: str = DEFAULT_HOST,
        port: int = DEFAULT_PORT,
        base_url: str = DEFAULT_BASE_URL,
        api_key: str = "",
        proxy_token: str = "",
        max_concurrent: int = DEFAULT_MAX_CONCURRENT,
        max_rpm: int = DEFAULT_MAX_RPM,
        min_spacing_sec: float = DEFAULT_MIN_SPACING_SEC,
        max_tokens: int = DEFAULT_MAX_TOKENS,
        upstream_timeout: float = DEFAULT_UPSTREAM_TIMEOUT,
        stats_path: str = DEFAULT_STATS_PATH,
        quota_sentinel: str = DEFAULT_QUOTA_SENTINEL,
        auth_sentinel: str = DEFAULT_AUTH_SENTINEL,
        backoff_scale: float = 1.0,
    ) -> None:
        self.host = host
        self.port = port
        self.base_url = base_url.rstrip("/")
        self.api_key = api_key
        self.proxy_token = proxy_token
        self.max_concurrent = max(1, min(2, int(max_concurrent)))
        self.max_rpm = max(1, int(max_rpm))
        self.min_spacing_sec = max(0.0, float(min_spacing_sec))
        self.max_tokens = max(1, int(max_tokens))
        self.upstream_timeout = max(1.0, float(upstream_timeout))
        self.stats_path = stats_path
        self.quota_sentinel = quota_sentinel
        self.auth_sentinel = auth_sentinel
        self.backoff_scale = max(0.0, float(backoff_scale))


class ProxyState:
    def __init__(self, cfg: ProxyConfig) -> None:
        self.cfg = cfg
        self.semaphore = threading.BoundedSemaphore(cfg.max_concurrent)
        self._lock = threading.Lock()
        self._request_times: collections.deque[float] = collections.deque()
        self._last_start_monotonic: float = 0.0

        self.shutting_down = False
        self.breaker_open = False
        self.breaker_kind: str | None = None
        self.breaker_code: str | None = None
        self.breaker_status: int = 0
        self.breaker_reason: str | None = None

        self.in_flight = 0
        self.peak_inflight = 0
        self.max_rpm_observed = 0
        self.calls = 0
        self.upstream_attempts = 0
        self.retries = 0
        self.status_429 = 0
        self.http200_body_errors = 0
        self.status_5xx = 0
        self.prompt_tokens = 0
        self.completion_tokens = 0
        self.total_tokens = 0
        self.total_latency_ms = 0.0
        self.completed_calls = 0
        self.request_ids: collections.deque[str] = collections.deque(maxlen=20)
        self._active_event = threading.Event()
        self._active_event.set()

    def pace_and_record_attempt(self) -> bool:
        """Wait until both sliding-window RPM and min spacing permit an upstream call.

        Returns False if shutting down or breaker tripped while waiting.
        """
        while True:
            wait = 0.0
            with self._lock:
                if self.shutting_down or self.breaker_open:
                    return False
                now = time.monotonic()
                while self._request_times and now - self._request_times[0] >= 60.0:
                    self._request_times.popleft()
                if len(self._request_times) >= self.cfg.max_rpm:
                    wait = max(wait, 60.0 - (now - self._request_times[0]) + 0.01)
                if self._last_start_monotonic > 0.0:
                    elapsed = now - self._last_start_monotonic
                    if elapsed < self.cfg.min_spacing_sec:
                        wait = max(wait, self.cfg.min_spacing_sec - elapsed)
                if wait <= 0.0:
                    self._request_times.append(now)
                    self._last_start_monotonic = now
                    rpm_now = len(self._request_times)
                    if rpm_now > self.max_rpm_observed:
                        self.max_rpm_observed = rpm_now
                    self.upstream_attempts += 1
                    return True
            # Sleep in small chunks so shutdown/breaker reacts promptly.
            time.sleep(min(wait, 0.25))

    def mark_call_start(self) -> None:
        with self._lock:
            self.calls += 1

    def enter_inflight(self) -> None:
        with self._lock:
            self.in_flight += 1
            if self.in_flight > self.peak_inflight:
                self.peak_inflight = self.in_flight
            self._active_event.clear()

    def exit_inflight(self) -> None:
        with self._lock:
            self.in_flight = max(0, self.in_flight - 1)
            if self.in_flight == 0:
                self._active_event.set()

    def wait_for_inflight_drain(self, timeout: float = 10.0) -> bool:
        return self._active_event.wait(timeout=timeout)

    def current_rpm(self) -> int:
        with self._lock:
            now = time.monotonic()
            while self._request_times and now - self._request_times[0] >= 60.0:
                self._request_times.popleft()
            return len(self._request_times)

    def record_request_id(self, req_id: str | None) -> None:
        if not req_id:
            return
        cleaned = req_id.strip()[:128]
        if not cleaned:
            return
        with self._lock:
            self.request_ids.append(cleaned)

    def record_usage(self, usage: Any) -> None:
        if not isinstance(usage, dict):
            return
        with self._lock:
            self.prompt_tokens += int(usage.get("prompt_tokens") or 0)
            self.completion_tokens += int(usage.get("completion_tokens") or 0)
            self.total_tokens += int(usage.get("total_tokens") or 0)

    def record_usage_and_latency(self, usage: Any, latency_ms: float) -> None:
        with self._lock:
            self.completed_calls += 1
            self.total_latency_ms += max(0.0, latency_ms)
            if isinstance(usage, dict):
                self.prompt_tokens += int(usage.get("prompt_tokens") or 0)
                self.completion_tokens += int(usage.get("completion_tokens") or 0)
                self.total_tokens += int(usage.get("total_tokens") or 0)

    def record_retry(self) -> None:
        with self._lock:
            self.retries += 1

    def record_429(self) -> None:
        with self._lock:
            self.status_429 += 1

    def record_http200_error(self) -> None:
        with self._lock:
            self.http200_body_errors += 1

    def record_5xx(self) -> None:
        with self._lock:
            self.status_5xx += 1

    def trip_quota_breaker(self, code: str | None, message: str | None, extra: dict[str, Any] | None = None) -> None:
        err_code = code or "insufficient_quota"
        reason = message or "Daily Coarena free-tier quota exhausted. Resets at 00:00 UTC."
        with self._lock:
            if not self.breaker_open:
                self.breaker_open = True
                self.breaker_kind = "quota"
                self.breaker_code = err_code
                self.breaker_status = 429
                self.breaker_reason = reason
        sentinel: dict[str, Any] = {
            "timestamp": utc_now_iso(),
            "code": err_code,
            "message": reason,
            "reset_hint": "00:00 UTC",
        }
        if isinstance(extra, dict):
            for k in ("limit_increase", "resets_at", "reset_at", "param"):
                if k in extra and extra[k] is not None:
                    sentinel[k] = extra[k]
        try:
            atomic_write_json(self.cfg.quota_sentinel, sentinel)
        except OSError:
            pass

    def trip_auth_breaker(self, status: int, code: str | None, message: str | None) -> None:
        err_code = code or ("unauthorized" if status == 401 else "forbidden")
        remediation = _auth_remediation(code)
        reason = message or remediation
        with self._lock:
            if not self.breaker_open:
                self.breaker_open = True
                self.breaker_kind = "auth"
                self.breaker_code = err_code
                self.breaker_status = status if status in (401, 402, 403) else 401
                self.breaker_reason = reason
        sentinel = {
            "timestamp": utc_now_iso(),
            "status": status,
            "code": err_code,
            "message": reason,
            "remediation": remediation,
        }
        try:
            atomic_write_json(self.cfg.auth_sentinel, sentinel)
        except OSError:
            pass

    def snapshot(self) -> dict[str, Any]:
        with self._lock:
            avg_lat = (self.total_latency_ms / self.completed_calls) if self.completed_calls else 0.0
            now = time.monotonic()
            while self._request_times and now - self._request_times[0] >= 60.0:
                self._request_times.popleft()
            return {
                "timestamp": utc_now_iso(),
                "calls": self.calls,
                "upstream_attempts": self.upstream_attempts,
                "completed_calls": self.completed_calls,
                "retries": self.retries,
                "status_429": self.status_429,
                "http200_body_errors": self.http200_body_errors,
                "status_5xx": self.status_5xx,
                "breaker_open": self.breaker_open,
                "breaker_kind": self.breaker_kind,
                "breaker_code": self.breaker_code,
                "breaker_reason": self.breaker_reason,
                "max_concurrent_limit": self.cfg.max_concurrent,
                "max_rpm_limit": self.cfg.max_rpm,
                "min_spacing_sec": self.cfg.min_spacing_sec,
                "in_flight": self.in_flight,
                "peak_inflight": self.peak_inflight,
                "rpm_60s": len(self._request_times),
                "max_rpm_observed": self.max_rpm_observed,
                "prompt_tokens": self.prompt_tokens,
                "completion_tokens": self.completion_tokens,
                "total_tokens": self.total_tokens,
                "avg_latency_ms": round(avg_lat, 1),
                "recent_request_ids": list(self.request_ids),
            }

    def write_stats(self) -> None:
        try:
            atomic_write_json(self.cfg.stats_path, self.snapshot())
        except OSError:
            pass


def _open_connection(scheme: str, host: str, port: int, timeout: float) -> http.client.HTTPConnection:
    if scheme == "https":
        ctx = ssl.create_default_context()
        return http.client.HTTPSConnection(host, port, timeout=timeout, context=ctx)
    return http.client.HTTPConnection(host, port, timeout=timeout)


def _get_header_ci(headers: Any, name: str) -> str | None:
    if headers is None:
        return None
    target = name.lower()
    if isinstance(headers, dict):
        for k, v in headers.items():
            if k.lower() == target:
                return str(v)
        return None
    return headers.get(name)


def _extract_req_id(headers: Any) -> str | None:
    for h in ("x-coarena-request-id", "x-request-id", "request-id"):
        val = _get_header_ci(headers, h)
        if val:
            return val
    return None


def _scan_sse_tail_for_error(tail: bytes, state: ProxyState) -> None:
    text = tail.decode("utf-8", errors="replace")
    for line in text.splitlines():
        line = line.strip()
        if not line.startswith("data:"):
            continue
        raw = line[5:].strip()
        if not raw or raw == "[DONE]":
            continue
        try:
            obj = json.loads(raw)
        except Exception:
            continue
        if isinstance(obj, dict):
            if "usage" in obj and isinstance(obj["usage"], dict):
                state.record_usage(obj["usage"])
            code, msg, err = extract_error_info(obj)
            if code or msg:
                state.record_http200_error()
                if code in QUOTA_ERROR_CODES:
                    state.trip_quota_breaker(code, msg, err)
                elif code in AUTH_ERROR_CODES:
                    state.trip_auth_breaker(401 if "key" in (code or "") else 403, code, msg)
                elif code in RATE_LIMIT_ERROR_CODES:
                    state.record_429()


class CoarenaProxyHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    state: ProxyState  # attached on server subclass

    def log_message(self, fmt: str, *args: Any) -> None:
        # Never log request lines/headers that could inadvertently carry sensitive metadata.
        return

    def _send_json(self, status: int, body: bytes, extra_headers: dict[str, str] | None = None) -> None:
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _check_proxy_auth(self) -> bool:
        expected = self.state.cfg.proxy_token
        if not expected:
            return False
        auth_hdr = self.headers.get("Authorization", "")
        candidate = ""
        if auth_hdr.lower().startswith("bearer "):
            candidate = auth_hdr[7:].strip()
        if not candidate:
            candidate = self.headers.get("X-Api-Key", "").strip()
        if not candidate:
            return False
        return hmac.compare_digest(candidate, expected)

    def _handle_healthz(self) -> None:
        snap = self.state.snapshot()
        payload = {
            "status": "draining" if self.state.shutting_down else ("breaker_open" if snap["breaker_open"] else "ok"),
            "breaker_open": snap["breaker_open"],
            "breaker_kind": snap["breaker_kind"],
            "breaker_reason": snap["breaker_reason"],
            "in_flight": snap["in_flight"],
            "peak_inflight": snap["peak_inflight"],
            "rpm_60s": snap["rpm_60s"],
            "max_concurrent": snap["max_concurrent_limit"],
            "max_rpm": snap["max_rpm_limit"],
        }
        self._send_json(200, json.dumps(payload).encode("utf-8"))

    def _dispatch(self) -> None:
        parsed_path = urllib.parse.urlsplit(self.path).path
        if parsed_path == "/healthz":
            self._handle_healthz()
            return

        if not (parsed_path == "/v1" or parsed_path.startswith("/v1/")):
            self._send_json(404, _error_json_bytes("not_found", f"Unsupported path: {parsed_path}"))
            return

        if not self._check_proxy_auth():
            self._send_json(401, _error_json_bytes("invalid_proxy_token", "Missing or invalid MIRA_PROXY_TOKEN.", "auth_error"))
            return

        if self.state.shutting_down:
            self._send_json(503, _error_json_bytes("server_draining", "Proxy is shutting down.", "server_error"))
            return

        if self.state.breaker_open:
            self._send_json(
                self.state.breaker_status or 429,
                _error_json_bytes(
                    self.state.breaker_code or "circuit_open",
                    self.state.breaker_reason or "Circuit breaker is open.",
                    "circuit_breaker",
                ),
            )
            return

        content_len = 0
        raw_cl = self.headers.get("Content-Length")
        if raw_cl:
            try:
                content_len = max(0, int(raw_cl))
            except ValueError:
                self._send_json(400, _error_json_bytes("invalid_request", "Invalid Content-Length header."))
                return
        req_body = self.rfile.read(content_len) if content_len > 0 else b""

        v1_target = normalize_v1_path(self.path)
        req_body, is_stream = clamp_token_fields(req_body, v1_target, self.state.cfg.max_tokens)

        upstream_headers: dict[str, str] = {}
        for k, v in self.headers.items():
            kl = k.lower()
            if kl in HOP_BY_HOP_HEADERS or kl in (
                "host",
                "authorization",
                "x-api-key",
                "content-length",
                "accept-encoding",
            ):
                continue
            upstream_headers[k] = v
        upstream_headers["Authorization"] = f"Bearer {self.state.cfg.api_key}"
        upstream_headers["Accept-Encoding"] = "identity"
        if req_body:
            upstream_headers["Content-Length"] = str(len(req_body))

        self.state.mark_call_start()
        self._forward_with_retries(v1_target, upstream_headers, req_body, is_stream)

    def _forward_with_retries(
        self,
        v1_target: str,
        upstream_headers: dict[str, str],
        req_body: bytes,
        is_stream: bool,
    ) -> None:
        cfg = self.state.cfg
        scheme, host, port, full_path = build_upstream_target(cfg.base_url, v1_target)

        rate_retries = 0
        transient_retries = 0
        started_any = False

        while True:
            if self.state.breaker_open:
                self._send_json(
                    self.state.breaker_status or 429,
                    _error_json_bytes(
                        self.state.breaker_code or "circuit_open",
                        self.state.breaker_reason or "Circuit breaker is open.",
                        "circuit_breaker",
                    ),
                )
                return

            self.state.semaphore.acquire()
            conn: http.client.HTTPConnection | None = None
            retry_sleep: float | None = None
            try:
                if not self.state.pace_and_record_attempt():
                    if self.state.breaker_open:
                        self._send_json(
                            self.state.breaker_status or 429,
                            _error_json_bytes(
                                self.state.breaker_code or "circuit_open",
                                self.state.breaker_reason or "Circuit breaker is open.",
                                "circuit_breaker",
                            ),
                        )
                    else:
                        self._send_json(503, _error_json_bytes("server_draining", "Proxy is shutting down."))
                    return

                self.state.enter_inflight()
                started_any = True
                t0 = time.monotonic()
                try:
                    conn = _open_connection(scheme, host, port, cfg.upstream_timeout)
                    conn.request(self.command, full_path, body=req_body if req_body else None, headers=upstream_headers)
                    resp = conn.getresponse()
                    status = resp.status
                    resp_headers = resp.headers
                    req_id = _extract_req_id(resp_headers)
                    self.state.record_request_id(req_id)

                    if is_stream and status == 200:
                        try:
                            self.send_response(200)
                            ctype = resp_headers.get("Content-Type", "text/event-stream")
                            self.send_header("Content-Type", ctype)
                            self.send_header("Cache-Control", "no-cache")
                            self.send_header("Connection", "close")
                            if req_id:
                                self.send_header("x-coarena-request-id", req_id)
                            self.end_headers()
                        except OSError:
                            return
                        tail = bytearray()
                        while True:
                            chunk = resp.read(4096)
                            if not chunk:
                                break
                            try:
                                self.wfile.write(chunk)
                                self.wfile.flush()
                            except OSError:
                                # Downstream client disconnected; never replay upstream generation.
                                return
                            tail.extend(chunk)
                            if len(tail) > 16384:
                                del tail[:-16384]
                        latency_ms = (time.monotonic() - t0) * 1000.0
                        _scan_sse_tail_for_error(bytes(tail), self.state)
                        self.state.record_usage_and_latency(None, latency_ms)
                        return

                    raw_body = resp.read()
                    latency_ms = (time.monotonic() - t0) * 1000.0
                    stripped_body = raw_body.lstrip() if status == 200 else raw_body
                    parsed_json: Any = None
                    if stripped_body:
                        try:
                            parsed_json = json.loads(stripped_body.decode("utf-8"))
                        except Exception:
                            parsed_json = None

                    err_code, err_msg, err_obj = extract_error_info(parsed_json)
                    should_retry_hdr = (_get_header_ci(resp_headers, "x-should-retry") or "").strip().lower()
                    retry_after_hdr = _get_header_ci(resp_headers, "retry-after")

                    # Route HTTP-200 body-embedded errors through identical breaker/retry logic.
                    if status == 200 and (err_code or err_msg):
                        self.state.record_http200_error()
                        if err_code in QUOTA_ERROR_CODES:
                            self.state.trip_quota_breaker(err_code, err_msg, err_obj)
                            self._send_json(429, stripped_body, {"x-coarena-request-id": req_id} if req_id else None)
                            return
                        if err_code in AUTH_ERROR_CODES:
                            if err_code == "payment_required":
                                auth_status = 402
                            elif err_code in ("model_api_terms_required", "insufficient_scope", "account_blocked", "account_withdrawn", "region_not_supported"):
                                auth_status = 403
                            else:
                                auth_status = 401
                            self.state.trip_auth_breaker(auth_status, err_code, err_msg)
                            self._send_json(auth_status, stripped_body, {"x-coarena-request-id": req_id} if req_id else None)
                            return
                        if err_code in RATE_LIMIT_ERROR_CODES:
                            self.state.record_429()
                            if should_retry_hdr == "false":
                                self.state.trip_quota_breaker(err_code, err_msg, err_obj)
                                self._send_json(429, stripped_body, {"x-coarena-request-id": req_id} if req_id else None)
                                return
                            if rate_retries < len(RATE_LIMIT_BACKOFF_SECS):
                                base_wait = parse_retry_after(retry_after_hdr)
                                if base_wait is None:
                                    base_wait = jitter(RATE_LIMIT_BACKOFF_SECS[rate_retries])
                                rate_retries += 1
                                self.state.record_retry()
                                retry_sleep = min(120.0, base_wait) * cfg.backoff_scale
                            else:
                                self._send_json(429, stripped_body, {"x-coarena-request-id": req_id} if req_id else None)
                                return
                        elif err_code in TRANSIENT_ERROR_CODES:
                            hdrs = {"x-coarena-request-id": req_id} if req_id else {}
                            if should_retry_hdr == "false":
                                hdrs["x-should-retry"] = "false"
                                self._send_json(502, stripped_body, hdrs)
                                return
                            if transient_retries < len(TRANSIENT_BACKOFF_SECS):
                                retry_sleep = jitter(TRANSIENT_BACKOFF_SECS[transient_retries]) * cfg.backoff_scale
                                transient_retries += 1
                                self.state.record_retry()
                            else:
                                self._send_json(502, stripped_body, hdrs)
                                return
                        else:
                            client_status = 404 if err_code == "model_not_found" else (413 if err_code == "request_too_large" else 400)
                            self._send_json(client_status, stripped_body, {"x-coarena-request-id": req_id} if req_id else None)
                            return
                    elif status in (401, 402, 403):
                        self.state.trip_auth_breaker(status, err_code, err_msg)
                        self._send_json(status, raw_body or _error_json_bytes(err_code or "auth_error", _auth_remediation(err_code)))
                        return
                    elif status == 429:
                        self.state.record_429()
                        if should_retry_hdr == "false" or err_code in QUOTA_ERROR_CODES:
                            self.state.trip_quota_breaker(err_code, err_msg, err_obj)
                            self._send_json(429, raw_body or _error_json_bytes("insufficient_quota", "Daily quota exhausted."))
                            return
                        if rate_retries < len(RATE_LIMIT_BACKOFF_SECS):
                            base_wait = parse_retry_after(retry_after_hdr)
                            if base_wait is None:
                                base_wait = jitter(RATE_LIMIT_BACKOFF_SECS[rate_retries])
                            rate_retries += 1
                            self.state.record_retry()
                            retry_sleep = min(120.0, base_wait) * cfg.backoff_scale
                        else:
                            self._send_json(429, raw_body, {"x-coarena-request-id": req_id} if req_id else None)
                            return
                    elif status in (408, 500, 502, 503, 504):
                        if status >= 500:
                            self.state.record_5xx()
                        hdrs = {"x-coarena-request-id": req_id} if req_id else {}
                        if should_retry_hdr == "false":
                            hdrs["x-should-retry"] = "false"
                            self._send_json(status, raw_body, hdrs)
                            return
                        if transient_retries < len(TRANSIENT_BACKOFF_SECS):
                            retry_sleep = jitter(TRANSIENT_BACKOFF_SECS[transient_retries]) * cfg.backoff_scale
                            transient_retries += 1
                            self.state.record_retry()
                        else:
                            self._send_json(status, raw_body, hdrs)
                            return
                    elif status in (400, 404, 413):
                        self._send_json(status, raw_body, {"x-coarena-request-id": req_id} if req_id else None)
                        return
                    else:
                        usage = parsed_json.get("usage") if isinstance(parsed_json, dict) else None
                        if status == 200:
                            self.state.record_usage_and_latency(usage, latency_ms)
                        hdrs: dict[str, str] = {}
                        if req_id:
                            hdrs["x-coarena-request-id"] = req_id
                        ctype = _get_header_ci(resp_headers, "Content-Type") or "application/json"
                        try:
                            self.send_response(status)
                            self.send_header("Content-Type", ctype)
                            self.send_header("Content-Length", str(len(stripped_body)))
                            self.send_header("Connection", "close")
                            for k, v in hdrs.items():
                                self.send_header(k, v)
                            self.end_headers()
                            self.wfile.write(stripped_body)
                        except OSError:
                            # Downstream disconnect after upstream completed; never retry generation.
                            return
                        return
                except (OSError, http.client.HTTPException, socket.timeout) as exc:
                    self.state.record_5xx()
                    if transient_retries < len(TRANSIENT_BACKOFF_SECS):
                        retry_sleep = jitter(TRANSIENT_BACKOFF_SECS[transient_retries]) * cfg.backoff_scale
                        transient_retries += 1
                        self.state.record_retry()
                    else:
                        self._send_json(
                            502,
                            _error_json_bytes("upstream_connection_error", f"Upstream connection failed: {type(exc).__name__}"),
                        )
                        return
            finally:
                if conn is not None:
                    try:
                        conn.close()
                    except Exception:
                        pass
                if started_any:
                    self.state.exit_inflight()
                    started_any = False
                self.state.semaphore.release()

            if retry_sleep is not None and retry_sleep > 0:
                end_t = time.monotonic() + retry_sleep
                while time.monotonic() < end_t:
                    if self.state.shutting_down or self.state.breaker_open:
                        break
                    time.sleep(min(0.25, end_t - time.monotonic()))

    def do_GET(self) -> None:  # noqa: N802
        self._dispatch()

    def do_POST(self) -> None:  # noqa: N802
        self._dispatch()


class CoarenaProxyServer(http.server.ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, server_address: tuple[str, int], state: ProxyState) -> None:
        handler_cls = type("BoundCoarenaProxyHandler", (CoarenaProxyHandler,), {"state": state})
        self.state = state
        super().__init__(server_address, handler_cls)


def run_preflight(cfg: ProxyConfig, model: str) -> int:
    """Validate API key, Model API terms, model availability, and daily quota."""
    scheme, host, port, models_path = build_upstream_target(cfg.base_url, "/v1/models")
    _, _, _, limits_path = build_upstream_target(cfg.base_url, "/v1/limits")
    headers = {
        "Authorization": f"Bearer {cfg.api_key}",
        "Accept": "application/json",
        "Accept-Encoding": "identity",
    }

    def _get_json(path: str) -> tuple[int, Any, str | None]:
        conn = _open_connection(scheme, host, port, 25.0)
        try:
            conn.request("GET", path, headers=headers)
            resp = conn.getresponse()
            raw = resp.read().lstrip()
            parsed = json.loads(raw.decode("utf-8")) if raw else {}
            req_id = _extract_req_id(resp.headers)
            return resp.status, parsed, req_id
        finally:
            conn.close()

    state = ProxyState(cfg)
    try:
        m_status, m_body, _ = _get_json(models_path)
    except (OSError, http.client.HTTPException, ValueError) as exc:
        print(f"WARN: Coarena /models preflight transient error ({type(exc).__name__}); proceeding.", file=sys.stderr)
        return 0

    if m_status in (401, 402, 403):
        code, msg, _ = extract_error_info(m_body)
        state.trip_auth_breaker(m_status, code, msg)
        print(f"ERROR: Coarena auth preflight failed (HTTP {m_status}, code={code}): {_auth_remediation(code)}", file=sys.stderr)
        return 21

    if m_status == 200:
        code, msg, err = extract_error_info(m_body)
        if code in AUTH_ERROR_CODES:
            state.trip_auth_breaker(401, code, msg)
            print(f"ERROR: Coarena auth error ({code}): {_auth_remediation(code)}", file=sys.stderr)
            return 21
        if code in QUOTA_ERROR_CODES:
            state.trip_quota_breaker(code, msg, err)
            print("ERROR: Coarena daily quota exhausted (resets 00:00 UTC).", file=sys.stderr)
            return 20
        items = m_body.get("data", []) if isinstance(m_body, dict) else []
        model_ids = {str(item.get("id", "")) for item in items if isinstance(item, dict)}
        if model_ids and model not in model_ids:
            print(f"ERROR: Required model {model!r} is not listed by Coarena /models.", file=sys.stderr)
            return 22
        print(f"OK: Coarena /models verified model {model!r} ({len(model_ids)} models listed).")
    elif m_status >= 500 or m_status == 429:
        print(f"WARN: Coarena /models returned HTTP {m_status}; proceeding cautiously.", file=sys.stderr)
    else:
        print(f"WARN: Coarena /models returned unexpected HTTP {m_status}; proceeding.", file=sys.stderr)

    try:
        l_status, l_body, _ = _get_json(limits_path)
    except (OSError, http.client.HTTPException, ValueError) as exc:
        print(f"WARN: Coarena /limits preflight transient error ({type(exc).__name__}); proceeding.", file=sys.stderr)
        return 0

    if l_status in (401, 402, 403):
        code, msg, _ = extract_error_info(l_body)
        state.trip_auth_breaker(l_status, code, msg)
        print(f"ERROR: Coarena /limits auth failed (HTTP {l_status}, code={code}): {_auth_remediation(code)}", file=sys.stderr)
        return 21

    if l_status == 429:
        code, msg, err = extract_error_info(l_body)
        if code in QUOTA_ERROR_CODES:
            state.trip_quota_breaker(code, msg, err)
            print("ERROR: Coarena daily quota exhausted (resets 00:00 UTC).", file=sys.stderr)
            return 20
        print("WARN: Coarena /limits rate-limited; proceeding.", file=sys.stderr)
        return 0

    if l_status == 200 and isinstance(l_body, dict):
        code, msg, err = extract_error_info(l_body)
        if code in QUOTA_ERROR_CODES:
            state.trip_quota_breaker(code, msg, err)
            print("ERROR: Coarena daily quota exhausted (resets 00:00 UTC).", file=sys.stderr)
            return 20
        data = l_body.get("data", l_body)
        if isinstance(data, dict):
            today = data.get("today")
            if isinstance(today, dict):
                left_usd = today.get("left_usd")
                req_left = today.get("requests_left")
                resets_at = today.get("resets_at") or "00:00 UTC"
                exhausted = False
                try:
                    if left_usd is not None and float(left_usd) <= 0.0:
                        exhausted = True
                except (TypeError, ValueError):
                    pass
                try:
                    if req_left is not None and int(req_left) <= 0:
                        exhausted = True
                except (TypeError, ValueError):
                    pass
                if exhausted:
                    state.trip_quota_breaker(
                        "insufficient_quota",
                        f"Daily Coarena free-tier quota exhausted (resets {resets_at}).",
                        {"resets_at": resets_at},
                    )
                    print(f"ERROR: Coarena daily quota exhausted (resets {resets_at}).", file=sys.stderr)
                    return 20
                print(f"OK: Coarena /limits checked (resets {resets_at}).")
    return 0


def config_from_env() -> ProxyConfig:
    return ProxyConfig(
        host=os.environ.get("PROXY_HOST", DEFAULT_HOST),
        port=int(os.environ.get("PROXY_PORT", str(DEFAULT_PORT))),
        base_url=os.environ.get("COARENA_BASE_URL", DEFAULT_BASE_URL),
        api_key=os.environ.get("COARENA_API_KEY", ""),
        proxy_token=os.environ.get("MIRA_PROXY_TOKEN", ""),
        max_concurrent=int(os.environ.get("PROXY_MAX_CONCURRENT", str(DEFAULT_MAX_CONCURRENT))),
        max_rpm=int(os.environ.get("PROXY_MAX_RPM", str(DEFAULT_MAX_RPM))),
        min_spacing_sec=float(os.environ.get("PROXY_MIN_SPACING_SEC", str(DEFAULT_MIN_SPACING_SEC))),
        max_tokens=int(os.environ.get("PROXY_MAX_TOKENS", str(DEFAULT_MAX_TOKENS))),
        upstream_timeout=float(os.environ.get("PROXY_UPSTREAM_TIMEOUT", str(DEFAULT_UPSTREAM_TIMEOUT))),
        stats_path=os.environ.get("PROXY_STATS_PATH", DEFAULT_STATS_PATH),
        quota_sentinel=os.environ.get("PROXY_QUOTA_SENTINEL", DEFAULT_QUOTA_SENTINEL),
        auth_sentinel=os.environ.get("PROXY_AUTH_SENTINEL", DEFAULT_AUTH_SENTINEL),
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Coarena local rate-limit & resilience proxy for Mira.")
    parser.add_argument("--preflight", action="store_true", help="Check /models and /limits then exit.")
    parser.add_argument("--model", default="gpt-6-2-sol", help="Required primary model ID for --preflight.")
    args = parser.parse_args(argv)

    cfg = config_from_env()
    if not cfg.api_key:
        print("ERROR: COARENA_API_KEY is not set.", file=sys.stderr)
        return 21

    if args.preflight:
        return run_preflight(cfg, args.model)

    if not cfg.proxy_token:
        print("ERROR: MIRA_PROXY_TOKEN is not set.", file=sys.stderr)
        return 2

    state = ProxyState(cfg)
    server = CoarenaProxyServer((cfg.host, cfg.port), state)

    def _shutdown(signum: int, _frame: Any) -> None:
        state.shutting_down = True
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, _shutdown)
    signal.signal(signal.SIGINT, _shutdown)

    print(
        f"Coarena proxy listening on http://{cfg.host}:{cfg.port}/v1 "
        f"(max_concurrent={cfg.max_concurrent}, max_rpm={cfg.max_rpm}, "
        f"min_spacing={cfg.min_spacing_sec}s, max_tokens_cap={cfg.max_tokens})",
        flush=True,
    )
    try:
        server.serve_forever(poll_interval=0.25)
    finally:
        state.shutting_down = True
        state.wait_for_inflight_drain(timeout=10.0)
        state.write_stats()
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
