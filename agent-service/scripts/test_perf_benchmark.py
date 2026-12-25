"""Offline-only test of benchmark logic, not a measurement of live services."""
import asyncio
import contextlib
import io
import json
import os
import sys
import tempfile
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import httpx

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from perf_benchmark import (stats, coverage_ms, turn, python_state, turn_success, summarize,
                            socket_failure_state, catalog_search_case, metric_delta)


def sync_checks():
    assert stats([1, 2, 3, 4, 5]) == {"n": 5, "p50": 3, "p95": 5, "p99": 5, "mean": 3.0}
    assert stats([]) == {"n": 0}
    assert coverage_ms([(0, 10_000_000), (5_000_000, 20_000_000), (30_000_000, 40_000_000)]) == 30
    assert socket_failure_state(ConnectionRefusedError(111, "refused")) == "offline"
    assert socket_failure_state(TimeoutError(10060, "timeout"), 0) == "offline"
    assert socket_failure_state(TimeoutError(10060, "timeout"), 1) == "unknown"
    assert socket_failure_state(TimeoutError(10060, "timeout")) == "unknown"
    assert socket_failure_state(PermissionError(10013, "denied"), 0) == "unknown"
    raw = '{"code":200,"data":{"items":[{"id":1,"name":"\u8363\u4e8b\u8fbe 300 \u9650\u91cf\u7248"}]}}'
    message, item = catalog_search_case(json.loads(raw.encode("utf-8")))
    assert item["product_name"] in message and item["product_id"] == 1
    assert metric_delta({"a": 5}, {"a": 6, "b": 2}) == {"a": 1, "b": 2}
    assert metric_delta({"a": 5}, {"a": 4}) is None
    row = dict(http_status=200, done_status="SENT", persisted=True, nonempty_answer=True,
               error=None, tools=["get_product_detail"])
    assert turn_success(row, "get_product_detail")
    for change in ({"done_status": "FAILED"}, {"persisted": False}, {"error": "sse_error"},
                   {"tools": []}, {"nonempty_answer": False}, {"http_status": 500}):
        assert not turn_success({**row, **change}, "get_product_detail")
    # Synthetic fixture checks the math and trace joining, not live performance.
    with tempfile.TemporaryDirectory() as d:
        folder = Path(d)
        (folder / "r.json").write_text(json.dumps({"rows": [
            {"trace": "bench-a", "concurrency": 1, "success": True, "duration_ms": 100},
            {"trace": "bench-b", "concurrency": 2, "success": False, "duration_ms": 100},
        ]}), encoding="utf-8")
        (folder / "p.log").write_text("\n".join("BENCH_TIMING " + json.dumps(v) for v in [
            {"kind": "model", "trace": "bench-a", "start_ns": 0, "end_ns": 30_000_000},
            {"kind": "model", "trace": "bench-a", "start_ns": 20_000_000, "end_ns": 50_000_000},
            {"kind": "turn", "trace": "bench-a", "status": "SENT"},
            {"kind": "model", "trace": "bench-a", "start_ns": 52_000_000, "end_ns": 190_000_000},
            {"kind": "tool", "trace": "bench-a", "tool": "x", "outcome": "ok", "duration_ms": 10},
            {"kind": "tool", "trace": "bench-b", "tool": "x", "outcome": "error", "duration_ms": 20},
            {"kind": "tool", "trace": "other", "tool": "x", "outcome": "ok", "duration_ms": 900},
        ]), encoding="utf-8")
        (folder / "j.log").write_text("BENCH_UPSTREAM trace=bench-a status=200 duration_ms=16.5", encoding="utf-8")
        with contextlib.redirect_stdout(io.StringIO()):
            summarize(SimpleNamespace(results=folder / "r.json", python_log=folder / "p.log", java_log=folder / "j.log",
                                      output=folder / "out.json", log_encoding="utf-8"))
        out = json.loads((folder / "out.json").read_text(encoding="utf-8"))
        assert out["upstream_headers_ms"]["p50"] == 16.5
        assert out["tool_success_latency_ms"]["x"]["n"] == 1
        assert out["tool_failure_count"] == 1
        assert out["levels"]["1"]["llm_wall_share_pct"]["p50"] == 50
        assert out["post_turn_model_calls_excluded"] == 1
        assert out["levels"]["2"]["llm_wall_share_pct"] == {"n": 0}
    print("PASS: percentile, interval union, terminal-success predicate and trace summarizer (offline fixtures only)")


async def main():
    from app.benchmark_timing import ModelTiming
    from app.trace_context import set_trace_id, reset_trace_id

    os.environ["PERF_TEST_FAKE_TOKEN"] = "mock-only"
    session = {"token_env": "PERF_TEST_FAKE_TOKEN", "conversation_id": 1}
    async def sample(body):
        async with httpx.AsyncClient(transport=httpx.MockTransport(lambda req: httpx.Response(
            200, headers={"content-type": "text/event-stream"}, text=body))) as client:
            return await turn(client, "http://mock.invalid", session, "read only", 1, "get_product_detail")
    good = 'event: start\ndata: {}\n\nevent: tool\ndata: {"name":"get_product_detail"}\n\nevent: persisted\ndata: {}\n\nevent: done\ndata: {"status":"SENT","content":"ok"}\n\n'
    assert (await sample(good))["success"]
    assert not (await sample(good.replace('"SENT"', '"FAILED"')))["success"]
    assert not (await sample(good.replace('event: persisted', 'event: other')))["success"]
    assert not (await sample(good.replace('get_product_detail', 'other')))["success"]
    assert not (await sample(good.replace('event: start', 'event: error')))["success"]
    async with httpx.AsyncClient(transport=httpx.MockTransport(lambda r: httpx.Response(200, json={}))) as client:
        assert await python_state(client, "http://mock.invalid") == "online"
    os.environ["AGENT_BENCH_TIMING"] = "1"
    marker = set_trace_id("bench-unit-test")
    try:
        handler = ModelTiming()
        with patch("app.benchmark_timing.emit") as emit:
            handler.on_chat_model_start({}, [], run_id="mock")
            handler.on_llm_end(None, run_id="mock")
            assert emit.call_count == 1
            args = emit.call_args.kwargs
            assert args["trace"] == "bench-unit-test" and args["end_ns"] >= args["start_ns"]
            assert not handler.starts
    finally:
        reset_trace_id(marker)
    print("PASS: percentile, interval union, SSE success/failure, health and model callback (offline fixtures only)")


if __name__ == "__main__":
    sync_checks()
    if "--sync-only" not in sys.argv:
        asyncio.run(main())
