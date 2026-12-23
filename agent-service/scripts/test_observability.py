# -*- coding: utf-8 -*-
"""可观测性自检：traceId 上下文/中间件、Prometheus 指标、Java 调用错误指标、滚动窗口告警。"""
import asyncio
import json
import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

import httpx  # noqa: E402
import yaml  # noqa: E402

from app import alerts, metrics, observability, tools  # noqa: E402
from app.context import user_id_var  # noqa: E402
from app.logging import log  # noqa: E402
from app.trace_context import (  # noqa: E402
    REQUEST_ID_HEADER,
    TraceIdLogFilter,
    TraceIdMiddleware,
    get_trace_id,
    reset_trace_id,
    resolve_trace_id,
    set_trace_id,
)


def check_trace_context():
    assert len(resolve_trace_id(None)) == 32
    assert resolve_trace_id("trace-ABC_123.9") == "trace-ABC_123.9"
    assert resolve_trace_id("bad id !") != "bad id !"
    assert resolve_trace_id("x" * 65) != "x" * 65

    token = set_trace_id("trace-unit-1")
    try:
        assert get_trace_id() == "trace-unit-1"
        record = __import__("logging").LogRecord("agent", 20, __file__, 1, "hello", (), None)
        TraceIdLogFilter().filter(record)
        assert record.trace_id == "trace-unit-1"
        headers = tools._internal_headers(8)
        assert headers[REQUEST_ID_HEADER] == "trace-unit-1"
    finally:
        reset_trace_id(token)
    assert get_trace_id() == "-"
    # HTTP 上下文外直接调工具，出站自动补 traceId（不是 '-'）
    token = set_trace_id("-")
    try:
        headers = tools._internal_headers(8)
        assert headers[REQUEST_ID_HEADER] and headers[REQUEST_ID_HEADER] != "-"
    finally:
        reset_trace_id(token)
    assert get_trace_id() == "-"

    async def scenario(header_value: str | None):
        seen = {}
        sent = []

        async def app(scope, receive, send):
            seen["trace"] = get_trace_id()
            await send({"type": "http.response.start", "status": 200, "headers": []})
            await send({"type": "http.response.body", "body": b"ok"})

        async def send(message):
            sent.append(message)

        headers = []
        if header_value is not None:
            headers.append((b"x-request-id", header_value.encode("utf-8")))
        await TraceIdMiddleware(app)({"type": "http", "headers": headers}, None, send)
        response_headers = {
            k.decode("latin-1").lower(): v.decode("latin-1")
            for k, v in sent[0]["headers"]
        }
        return seen["trace"], response_headers.get("x-request-id"), get_trace_id()

    trace, echoed, after = asyncio.run(scenario("java-trace-001"))
    assert trace == "java-trace-001" and echoed == "java-trace-001" and after == "-"
    trace, echoed, after = asyncio.run(scenario("bad id!"))
    assert len(trace) == 32 and trace == echoed and after == "-"
    print("OK traceId：入站校验/响应头/ContextVar/日志过滤/Java 出站 X-Request-Id")
    log.info("observability self-check trace log line")


def check_metrics_and_java_errors():
    # 直接打点（不经过业务工具）验证所有指标族都存在且标签正确
    metrics.observe_after_sale_precheck(
        decision="eligible", reason_code="OBS_REASON", matched_rule_id="OBS-001",
        policy_version="obs-v1", missing_fields=["order.status", "order.status"], duration_s=0.02,
    )
    metrics.observe_policy_rag(
        query="obs query", policy_version="obs-v1",
        clauses=[{"rule_id": "OBS-001", "score": 0.88}],
        embed_ms=12.3, milvus_ms=4.5, total_ms=20.0, outcome="ok",
    )
    observability.record_policy_rag(
        query="obs empty", policy_version="obs-v1", clauses=[], embed_ms=1.0,
        milvus_ms=1.0, total_ms=2.0, outcome="empty",
    )
    metrics.observe_java_request(
        tool="obs_tool", method="GET", path="/internal/orders/SG123456",
        status_code=400, error_code="40006", outcome="not_found", duration_s=0.03,
    )
    observability.record_planner_invalid(goal="after_sale", reason="obs_reason")
    observability.record_planner_plan(goal="after_sale", steps=[{"tool": "search_products"}])
    observability.record_tool_result(tool="obs_tool", content=json.dumps({"ok": True, "data": {}}), duration_s=0.01)
    observability.record_tool_result(
        tool="obs_tool", content=json.dumps({"ok": False, "error_code": "upstream_error"}), duration_s=0.02,
    )
    observability.record_turn(goal="after_sale", status="FAILED", failure_code="tool_error", legacy=False)
    observability.record_fallback(goal="after_sale", failure_code="tool_error", stage="graph_fallback")
    observability.record_retry(route="stream", reason="tool_miss")
    observability.record_policy_index(status={"available": False, "policy_version": "obs-v1"}, duration_s=0.01)
    text = metrics.render_metrics()[0].decode("utf-8")
    expected_parts = [
        "agent_after_sale_precheck_total", 'decision="eligible"', 'reason_code="OBS_REASON"',
        'matched_rule_id="OBS-001"', 'policy_version="obs-v1"',
        "agent_after_sale_precheck_missing_fact_total", 'fact="order.status"',
        "agent_after_sale_precheck_duration_seconds",
        "agent_policy_rag_requests_total", 'outcome="ok"', 'outcome="empty"',
        "agent_policy_rag_rule_hits_total", 'rule_id="OBS-001"',
        "agent_policy_rag_duration_seconds", 'phase="embedding"', 'phase="milvus"', 'phase="total"',
        "agent_policy_rag_top_score", "agent_policy_rag_clauses_returned",
        "agent_java_requests_total", 'tool="obs_tool"', 'path="/internal/orders/{orderNo}"',
        'error_code="40006"', 'outcome="not_found"',
        "agent_java_request_duration_seconds",
        "agent_planner_invalid_total", 'reason="obs_reason"',
        "agent_planner_plans_total", 'tools="search_products"', "agent_planner_tool_selected_total",
        "agent_planner_routing_mismatch_total", 'family="product_tool_for_after_sale"',
        "agent_tool_calls_total", 'outcome="upstream_error"',
        "agent_tool_duration_seconds",
        "agent_turns_total", 'status="FAILED"', "agent_fallbacks_total",
        "agent_route_retries_total", 'reason="tool_miss"',
        "agent_policy_index_available", 'policy_version="obs-v1"',
        "agent_policy_index_check_duration_seconds",
    ]
    missing = [part for part in expected_parts if part not in text]
    assert not missing, f"缺少指标/标签: {missing}"
    assert metrics.normalize_java_path("/internal/aftersales/AS202612210001") == "/internal/aftersales/{ticketNo}"
    assert metrics.normalize_java_path("/internal/products/123/review") == "/internal/products/{productId}/review"
    assert metrics.extract_java_error_code("get_after_sale_detail http=400 code=40013", 400) == "40013"
    assert metrics.extract_java_error_code("transport boom", 0) == "transport"

    # Java 40013 真实走 _internal_json_request 的解析分支 + 指标落盘
    class FakeResp:
        status_code = 400
        headers = {}
        text = '{"code":40013,"message":"售后单不存在或无权查看"}'

        def json(self):
            return {"code": 40013, "message": "售后单不存在或无权查看"}

    class FakeClient:
        async def get(self, *a, **kw):
            return FakeResp()

    real_get_client = tools.get_client
    token = user_id_var.set("8")
    tools.get_client = lambda: FakeClient()
    try:
        data, err = asyncio.run(tools._internal_json_request(
            "GET", "/internal/aftersales/AS202612210001", tool="obs_java_tool",
        ))
    finally:
        tools.get_client = real_get_client
        user_id_var.reset(token)
    assert data is None and err["error_code"] == "not_found", err
    text = metrics.render_metrics()[0].decode("utf-8")
    assert 'tool="obs_java_tool"' in text and 'error_code="40013"' in text and 'outcome="not_found"' in text, text[-2000:]

    # Java 超时指标
    class TimeoutClient:
        async def get(self, *a, **kw):
            raise httpx.ReadTimeout("timeout", request=httpx.Request("GET", "http://127.0.0.1:8080/x"))

    token = user_id_var.set("8")
    tools.get_client = lambda: TimeoutClient()
    try:
        data, err = asyncio.run(tools._internal_json_request(
            "GET", "/internal/orders/SG1", tool="obs_timeout_tool",
        ))
    finally:
        tools.get_client = real_get_client
        user_id_var.reset(token)
    assert data is None and err["error_code"] == "upstream_error", err
    text = metrics.render_metrics()[0].decode("utf-8")
    assert 'tool="obs_timeout_tool"' in text and 'outcome="timeout"' in text, "缺少超时指标"
    print("OK Prometheus 指标：预检/RAG/Java 40006/40013/超时/工具/planner 分路/fallback/索引健康")


def check_alerts():
    cfg = alerts.AlertConfig(
        window_s=300, baseline_s=300, min_samples_rag=20, min_samples_tool=20,
        min_samples_turn=10, min_samples_planner=10,
        rag_empty_threshold=0.3, tool_error_threshold=0.2, fallback_threshold=0.1,
        planner_invalid_threshold=0.1, spike_delta=0.1,
    )
    now = 10_000.0
    w = alerts.RollingEventWindow()

    def alert_map(policy_status=None):
        return {a["name"]: a for a in alerts.evaluate_alerts(
            config=cfg, policy_status=policy_status, now=now, window=w,
        )}

    # 样本不足不告警；RAG 空命中达到阈值触发
    for _ in range(10):
        w.record("rag_ok", at=now - 10)
    assert not alert_map()["rag_empty_rate_high"]["active"]
    for _ in range(10):
        w.record("rag_empty", at=now - 10)
    a = alert_map()["rag_empty_rate_high"]
    assert a["active"] and a["value"] == 0.5 and a["samples"] == 20, a

    # 工具错误率突增：基线 22 次中 2 错，当前 18 次中 8 错
    w = alerts.RollingEventWindow()
    for _ in range(20):
        w.record("tool_ok", at=now - 450)   # 基线窗口 [9400, 9700)
    for _ in range(2):
        w.record("tool_error", at=now - 450)
    for _ in range(12):
        w.record("tool_ok", at=now - 50)    # 当前窗口 [9700, 10000]
    for _ in range(8):
        w.record("tool_error", at=now - 50)
    a = {x["name"]: x for x in alerts.evaluate_alerts(config=cfg, now=now, window=w)}["tool_error_rate_spike"]
    assert a["active"] and a["value"] > 0.2 and a["baseline_value"] < a["value"], a

    # fallback 率：10 轮中 2 次 fallback 触发；planner_invalid 同法
    w = alerts.RollingEventWindow()
    for _ in range(10):
        w.record("turn", at=now - 20)
    for _ in range(2):
        w.record("fallback", at=now - 20)
    for _ in range(10):
        w.record("planner_ok", at=now - 20)
    for _ in range(2):
        w.record("planner_invalid", at=now - 20)
    amap = {x["name"]: x for x in alerts.evaluate_alerts(config=cfg, now=now, window=w)}
    assert amap["fallback_rate_spike"]["active"] and amap["planner_invalid_rate_spike"]["active"], amap

    # 政策索引不可用是独立 critical，且不依赖样本窗口
    amap = alert_map(policy_status={"available": False, "policy_version": "obs-v1", "reason": "missing"})
    assert amap["policy_index_unavailable"]["active"] is True
    assert amap["policy_index_unavailable"]["severity"] == "critical"

    # AlertMonitor 状态切换日志只在变化时打印，快照可查询
    monitor = alerts.AlertMonitor(config=cfg, window=alerts.RollingEventWindow())
    snap1 = monitor.evaluate(policy_status={"available": False, "policy_version": "obs-v1"})
    assert "policy_index_unavailable" in snap1["active_alerts"]
    assert monitor.snapshot()["checked_at"]
    monitor.evaluate(policy_status={"available": True, "policy_version": "obs-v1"})
    assert "policy_index_unavailable" not in (monitor.snapshot() or {}).get("active_alerts", [])

    # 环境变量阈值可调
    old = os.environ.copy()
    try:
        os.environ["OBS_ALERT_RAG_EMPTY_THRESHOLD"] = "0.42"
        os.environ["OBS_ALERT_MIN_SAMPLES_TOOL"] = "3"
        env_cfg = alerts.AlertConfig.from_env()
        assert env_cfg.rag_empty_threshold == 0.42 and env_cfg.min_samples_tool == 3
    finally:
        os.environ.clear()
        os.environ.update(old)

    # Prometheus 规则文件存在且可解析（告警规则没有被 YAML 语法破坏）
    rules_path = ROOT / "ops" / "observability" / "prometheus" / "agent_alerts.yml"
    rules = yaml.safe_load(rules_path.read_text(encoding="utf-8"))
    names = {rule["alert"] for group in rules["groups"] for rule in group["rules"]}
    for required in ("AgentPolicyIndexUnavailable", "AgentPolicyRagEmptyRateHigh",
                     "AgentToolErrorRateSpike", "AgentFallbackRateSpike"):
        assert required in names, required
    print("OK 滚动窗口告警：RAG 空命中率/工具错误率突增/fallback/planner_invalid/索引不可用 + 规则文件")


def main():
    alerts.reset_event_window()
    check_trace_context()
    check_metrics_and_java_errors()
    check_alerts()
    alerts.reset_event_window()
    print("可观测性自检全部通过")


if __name__ == "__main__":
    main()
