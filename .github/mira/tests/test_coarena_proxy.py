#!/usr/bin/env python3
"""Unit tests for .github/mira/coarena_proxy.py using a local mock upstream server."""

from __future__ import annotations

import concurrent.futures
import http.client
import http.server
import json
import os
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from typing import Any

MIRA_DIR = Path(__file__).resolve().parent.parent
if str(MIRA_DIR) not in sys.path:
    sys.path.insert(0, str(MIRA_DIR))

import coarena_proxy as cp  # noqa: E402


class MockUpstreamState:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.in_flight = 0
        self.peak_inflight = 0
        self.calls = 0
        self.timestamps: list[float] = []
        self.seen_requests: list[dict[str, Any]] = []
        self.handler = None


class MockUpstreamServer(http.server.ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self) -> None:
        self.mock = MockUpstreamState()

        mock_ref = self.mock

        class Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, fmt: str, *args: Any) -> None:
                return

            def _handle(self) -> None:
                cl = int(self.headers.get("Content-Length") or "0")
                raw = self.rfile.read(cl) if cl > 0 else b""
                with mock_ref.lock:
                    mock_ref.calls += 1
                    call_idx = mock_ref.calls
                    mock_ref.in_flight += 1
                    if mock_ref.in_flight > mock_ref.peak_inflight:
                        mock_ref.peak_inflight = mock_ref.in_flight
                    mock_ref.timestamps.append(time.monotonic())
                    mock_ref.seen_requests.append({
                        "method": self.command,
                        "path": self.path,
                        "headers": {k.lower(): v for k, v in self.headers.items()},
                        "body": json.loads(raw.decode("utf-8")) if raw else None,
                    })
                try:
                    status, body_bytes, hdrs = mock_ref.handler(call_idx, self.command, self.path, raw)
                    self.send_response(status)
                    for k, v in hdrs.items():
                        self.send_header(k, v)
                    self.send_header("Content-Length", str(len(body_bytes)))
                    self.send_header("Connection", "close")
                    self.end_headers()
                    self.wfile.write(body_bytes)
                finally:
                    with mock_ref.lock:
                        mock_ref.in_flight -= 1

            def do_GET(self) -> None:  # noqa: N802
                self._handle()

            def do_POST(self) -> None:  # noqa: N802
                self._handle()

        super().__init__(("127.0.0.1", 0), Handler)


class CoarenaProxyTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmpdir = tempfile.TemporaryDirectory()
        self.upstream = MockUpstreamServer()
        self.upstream_thread = threading.Thread(target=self.upstream.serve_forever, daemon=True)
        self.upstream_thread.start()
        self.upstream_port = self.upstream.server_address[1]
        self.proxy_server = None
        self.proxy_thread = None

    def tearDown(self) -> None:
        if self.proxy_server is not None:
            self.proxy_server.shutdown()
            self.proxy_server.server_close()
        self.upstream.shutdown()
        self.upstream.server_close()
        self.tmpdir.cleanup()

    def _start_proxy(self, **overrides: Any) -> tuple[int, cp.ProxyConfig, cp.ProxyState]:
        cfg = cp.ProxyConfig(
            host="127.0.0.1",
            port=0,
            base_url=f"http://127.0.0.1:{self.upstream_port}/api/v1",
            api_key="coarena-secret-test-key",
            proxy_token="ephemeral-proxy-token",
            max_concurrent=overrides.get("max_concurrent", 1),
            max_rpm=overrides.get("max_rpm", 24),
            min_spacing_sec=overrides.get("min_spacing_sec", 0.0),
            max_tokens=overrides.get("max_tokens", 12288),
            upstream_timeout=overrides.get("upstream_timeout", 10.0),
            stats_path=os.path.join(self.tmpdir.name, "stats.json"),
            quota_sentinel=os.path.join(self.tmpdir.name, "quota.json"),
            auth_sentinel=os.path.join(self.tmpdir.name, "auth.json"),
            backoff_scale=overrides.get("backoff_scale", 0.01),
        )
        state = cp.ProxyState(cfg)
        self.proxy_server = cp.CoarenaProxyServer(("127.0.0.1", 0), state)
        self.proxy_thread = threading.Thread(target=self.proxy_server.serve_forever, daemon=True)
        self.proxy_thread.start()
        return self.proxy_server.server_address[1], cfg, state

    def _post(self, port: int, path: str, body: dict[str, Any] | None, token: str | None = "ephemeral-proxy-token", extra_headers: dict[str, str] | None = None) -> tuple[int, bytes, Any]:
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=15)
        try:
            headers = {"Content-Type": "application/json", "Accept-Encoding": "gzip, deflate"}
            if token is not None:
                headers["Authorization"] = f"Bearer {token}"
            if extra_headers:
                headers.update(extra_headers)
            data = json.dumps(body).encode("utf-8") if body is not None else None
            conn.request("POST", path, body=data, headers=headers)
            resp = conn.getresponse()
            return resp.status, resp.read(), resp.headers
        finally:
            conn.close()

    def test_auth_headers_token_cap_and_prefix_normalization(self) -> None:
        self.upstream.mock.handler = lambda i, m, p, b: (
            200,
            json.dumps({"id": "chatcmpl-1", "usage": {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15}}).encode("utf-8"),
            {"Content-Type": "application/json", "x-coarena-request-id": "req-abc-1"},
        )
        port, cfg, state = self._start_proxy()

        # Missing/wrong token -> 401
        st, _, _ = self._post(port, "/v1/chat/completions", {"model": "gpt-6-2-sol"}, token=None)
        self.assertEqual(st, 401)
        st, _, _ = self._post(port, "/v1/chat/completions", {"model": "gpt-6-2-sol"}, token="wrong")
        self.assertEqual(st, 401)
        self.assertEqual(self.upstream.mock.calls, 0)

        # Valid call with duplicate /v1 prefix & oversized max_tokens
        st, raw, _ = self._post(
            port,
            "/v1/v1/chat/completions",
            {"model": "gpt-6-2-sol", "max_tokens": 99999},
            extra_headers={"Host": "evil.example"},
        )
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(raw)["id"], "chatcmpl-1")
        seen = self.upstream.mock.seen_requests[0]
        self.assertEqual(seen["path"], "/api/v1/chat/completions")
        self.assertEqual(seen["headers"]["authorization"], "Bearer coarena-secret-test-key")
        self.assertEqual(seen["headers"]["accept-encoding"], "identity")
        self.assertEqual(seen["headers"]["host"], f"127.0.0.1:{self.upstream_port}")
        self.assertEqual(seen["body"]["max_tokens"], 12288)

        # Omitted max_tokens -> set to 12288
        st2, _, _ = self._post(port, "/v1/chat/completions", {"model": "gpt-6-2-sol"})
        self.assertEqual(st2, 200)
        self.assertEqual(self.upstream.mock.seen_requests[1]["body"]["max_tokens"], 12288)

        state.write_stats()
        stats = json.loads(Path(cfg.stats_path).read_text(encoding="utf-8"))
        self.assertEqual(stats["total_tokens"], 30)
        self.assertIn("req-abc-1", stats["recent_request_ids"])
        self.assertNotIn("coarena-secret-test-key", Path(cfg.stats_path).read_text(encoding="utf-8"))

    def test_concurrency_cap_1_and_2(self) -> None:
        def slow_ok(i, m, p, b):
            time.sleep(0.08)
            return 200, b'{"id":"ok"}', {"Content-Type": "application/json"}

        self.upstream.mock.handler = slow_ok
        port, _, state = self._start_proxy(max_concurrent=1)
        with concurrent.futures.ThreadPoolExecutor(max_workers=6) as ex:
            results = list(ex.map(lambda _: self._post(port, "/v1/chat/completions", {"model": "gpt-6-2-sol"})[0], range(6)))
        self.assertEqual(results, [200] * 6)
        self.assertEqual(self.upstream.mock.peak_inflight, 1)
        self.assertEqual(state.snapshot()["peak_inflight"], 1)

        # Re-test with max_concurrent=2
        self.tearDown()
        self.setUp()
        self.upstream.mock.handler = slow_ok
        port2, _, state2 = self._start_proxy(max_concurrent=2)
        with concurrent.futures.ThreadPoolExecutor(max_workers=6) as ex:
            results2 = list(ex.map(lambda _: self._post(port2, "/v1/chat/completions", {"model": "gpt-6-2-sol"})[0], range(6)))
        self.assertEqual(results2, [200] * 6)
        self.assertLessEqual(self.upstream.mock.peak_inflight, 2)
        self.assertLessEqual(state2.snapshot()["peak_inflight"], 2)

    def test_rpm_min_spacing_pacing(self) -> None:
        self.upstream.mock.handler = lambda i, m, p, b: (200, b'{"ok":true}', {"Content-Type": "application/json"})
        port, _, _ = self._start_proxy(max_concurrent=1, min_spacing_sec=0.12)
        for _ in range(3):
            self.assertEqual(self._post(port, "/v1/chat/completions", {"model": "gpt-6-2-sol"})[0], 200)
        ts = self.upstream.mock.timestamps
        self.assertEqual(len(ts), 3)
        self.assertGreaterEqual(ts[1] - ts[0], 0.10)
        self.assertGreaterEqual(ts[2] - ts[1], 0.10)

    def test_transient_429_retries_and_succeeds(self) -> None:
        def flaky_429(i, m, p, b):
            if i == 1:
                return 429, b'{"error":{"code":"rate_limit_exceeded","message":"Slow down"}}', {"Content-Type": "application/json", "Retry-After": "0.1"}
            return 200, b'{"id":"recovered"}', {"Content-Type": "application/json"}

        self.upstream.mock.handler = flaky_429
        port, _, state = self._start_proxy(backoff_scale=0.1)
        st, raw, _ = self._post(port, "/v1/chat/completions", {"model": "gpt-6-2-sol"})
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(raw)["id"], "recovered")
        self.assertEqual(self.upstream.mock.calls, 2)
        self.assertEqual(state.snapshot()["retries"], 1)
        self.assertEqual(state.snapshot()["status_429"], 1)

    def test_daily_quota_429_trips_breaker_once(self) -> None:
        self.upstream.mock.handler = lambda i, m, p, b: (
            429,
            b'{"error":{"code":"insufficient_quota","message":"Daily limit reached","limit_increase":"available"}}',
            {"Content-Type": "application/json", "x-should-retry": "false"},
        )
        port, cfg, state = self._start_proxy()
        st1, _, _ = self._post(port, "/v1/chat/completions", {"model": "gpt-6-2-sol"})
        st2, _, _ = self._post(port, "/v1/chat/completions", {"model": "gpt-6-2-sol"})
        self.assertEqual(st1, 429)
        self.assertEqual(st2, 429)
        self.assertEqual(self.upstream.mock.calls, 1)
        self.assertTrue(state.breaker_open)
        sentinel = json.loads(Path(cfg.quota_sentinel).read_text(encoding="utf-8"))
        self.assertEqual(sentinel["reset_hint"], "00:00 UTC")
        self.assertEqual(sentinel["limit_increase"], "available")

    def test_http200_newline_padding_and_embedded_error(self) -> None:
        def padded(i, m, p, b):
            if i == 1:
                return 200, b'\n\n\n{"error":{"code":"rate_limit_exceeded","message":"padded 429"}}', {"Content-Type": "application/json"}
            return 200, b'\n\n{"id":"clean-after-padding"}', {"Content-Type": "application/json"}

        self.upstream.mock.handler = padded
        port, _, state = self._start_proxy(backoff_scale=0.01)
        st, raw, _ = self._post(port, "/v1/chat/completions", {"model": "gpt-6-2-sol"})
        self.assertEqual(st, 200)
        self.assertFalse(raw.startswith(b"\n"))
        self.assertEqual(json.loads(raw)["id"], "clean-after-padding")
        self.assertEqual(self.upstream.mock.calls, 2)
        self.assertEqual(state.snapshot()["http200_body_errors"], 1)

    def test_401_api_key_expired_writes_auth_sentinel(self) -> None:
        self.upstream.mock.handler = lambda i, m, p, b: (
            401,
            b'{"error":{"code":"api_key_expired","message":"Key expired"}}',
            {"Content-Type": "application/json"},
        )
        port, cfg, state = self._start_proxy()
        st, _, _ = self._post(port, "/v1/chat/completions", {"model": "gpt-6-2-sol"})
        self.assertEqual(st, 401)
        self.assertEqual(self.upstream.mock.calls, 1)
        self.assertTrue(state.breaker_open)
        sentinel = json.loads(Path(cfg.auth_sentinel).read_text(encoding="utf-8"))
        self.assertEqual(sentinel["code"], "api_key_expired")
        self.assertIn("expired", sentinel["remediation"].lower())

    def test_healthz_endpoint(self) -> None:
        port, _, _ = self._start_proxy()
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
        try:
            conn.request("GET", "/healthz")
            resp = conn.getresponse()
            data = json.loads(resp.read().decode("utf-8"))
            self.assertEqual(resp.status, 200)
            self.assertEqual(data["status"], "ok")
            self.assertEqual(data["max_concurrent"], 1)
        finally:
            conn.close()

    def test_preflight_modes(self) -> None:
        cfg = cp.ProxyConfig(
            base_url=f"http://127.0.0.1:{self.upstream_port}/api/v1",
            api_key="test-key",
            quota_sentinel=os.path.join(self.tmpdir.name, "q.json"),
            auth_sentinel=os.path.join(self.tmpdir.name, "a.json"),
        )
        # Missing model -> 22
        self.upstream.mock.handler = lambda i, m, p, b: (
            200,
            json.dumps({"data": [{"id": "other-model"}]}).encode("utf-8"),
            {"Content-Type": "application/json"},
        )
        self.assertEqual(cp.run_preflight(cfg, "gpt-6-2-sol"), 22)

        # Auth error -> 21
        self.upstream.mock.handler = lambda i, m, p, b: (
            401,
            b'{"error":{"code":"invalid_api_key"}}',
            {"Content-Type": "application/json"},
        )
        self.assertEqual(cp.run_preflight(cfg, "gpt-6-2-sol"), 21)

        # Exhausted quota -> 20
        def quota_handler(i, m, p, b):
            if p.endswith("/models"):
                return 200, b'{"data":[{"id":"gpt-6-2-sol"}]}', {"Content-Type": "application/json"}
            return 200, b'{"data":{"today":{"left_usd":0,"resets_at":"00:00 UTC"}}}', {"Content-Type": "application/json"}

        self.upstream.mock.handler = quota_handler
        self.assertEqual(cp.run_preflight(cfg, "gpt-6-2-sol"), 20)


    def test_503_with_x_should_retry_false_does_not_retry(self) -> None:
        self.upstream.mock.handler = lambda i, m, p, b: (
            503,
            b'{"error":{"code":"server_busy","message":"No retry"}}',
            {"Content-Type": "application/json", "x-should-retry": "false"},
        )
        port, _, state = self._start_proxy()
        st, _, hdrs = self._post(port, "/v1/chat/completions", {"model": "gpt-6-2-sol"})
        self.assertEqual(st, 503)
        self.assertEqual(self.upstream.mock.calls, 1)
        self.assertEqual((hdrs.get("x-should-retry") or "").lower(), "false")
        self.assertEqual(state.snapshot()["retries"], 0)

if __name__ == "__main__":
    unittest.main()
