# -*- coding: utf-8 -*-
"""Prometheus 指标定义与低开销打点函数（不负责告警判定/滑动窗口）。

导出入口：GET /metrics（app/routes/observability.py）。
告警规则：ops/observability/prometheus/agent_alerts.yml；进程内滚动窗口告警见 app/alerts.py。
"""
from __future__ import annotations

import json
import re

from prometheus_client import CONTENT_TYPE_LATEST, Counter, Gauge, Histogram, generate_latest

from app.logging import log

# ---------------------------------------------------------------------------
# 售后预检指标
# ---------------------------------------------------------------------------
PRECHECK_TOTAL = Counter(
    "agent_after_sale_precheck",
    "售后预检次数（decision/reason_code/matched_rule_id/policy_version）",
    ["decision", "reason_code", "matched_rule_id", "policy_version"],
)
PRECHECK_MISSING_FACT = Counter(
    "agent_after_sale_precheck_missing_fact",
    "售后预检缺失事实次数（fact 为内部事实路径，仅用于诊断）",
    ["fact", "policy_version"],
)
PRECHECK_DURATION = Histogram(
    "agent_after_sale_precheck_duration_seconds",
    "售后预检整体耗时（含 Java 只读预检支撑）",
    buckets=(0.02, 0.05, 0.1, 0.25, 0.5, 1.0, 2.0, 5.0),
)

# ---------------------------------------------------------------------------
# 政策 RAG 指标
# ---------------------------------------------------------------------------
RAG_REQUESTS = Counter(
    "agent_policy_rag_requests",
    "政策 RAG 查询次数（outcome=ok|empty|error）",
    ["outcome", "policy_version"],
)
RAG_RULE_HITS = Counter(
    "agent_policy_rag_rule_hits",
    "政策 RAG 返回条款命中次数（rule_id 维度）",
    ["rule_id", "policy_version"],
)
RAG_DURATION = Histogram(
    "agent_policy_rag_duration_seconds",
    "政策 RAG 各阶段耗时（phase=embedding|milvus|total）",
    ["phase"],
    buckets=(0.01, 0.05, 0.1, 0.25, 0.5, 1.0, 2.0, 5.0, 10.0),
)
RAG_TOP_SCORE = Histogram(
    "agent_policy_rag_top_score",
    "政策 RAG 最高相似度分数分布",
    buckets=(0.0, 0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9, 1.0),
)
RAG_CLAUSES_RETURNED = Histogram(
    "agent_policy_rag_clauses_returned",
    "政策 RAG 单次返回条款数",
    buckets=(0, 1, 2, 3, 5, 10),
)

# ---------------------------------------------------------------------------
# 工具 / Java 调用指标
# ---------------------------------------------------------------------------
TOOL_CALLS = Counter(
    "agent_tool_calls",
    "Agent 工具调用次数（outcome=ok 或工具错误码）",
    ["tool", "outcome"],
)
TOOL_DURATION = Histogram(
    "agent_tool_duration_seconds",
    "Agent 工具调用耗时",
    ["tool"],
    buckets=(0.01, 0.05, 0.1, 0.25, 0.5, 1.0, 2.0, 5.0, 10.0),
)
JAVA_REQUESTS = Counter(
    "agent_java_requests",
    "Python 调 Java 内部接口次数（含失败率/40006/40013/超时诊断维度）",
    ["tool", "method", "path", "status", "error_code", "outcome"],
)
JAVA_DURATION = Histogram(
    "agent_java_request_duration_seconds",
    "Python 调 Java 内部接口耗时",
    ["tool", "path"],
    buckets=(0.01, 0.05, 0.1, 0.25, 0.5, 1.0, 2.0, 5.0, 10.0),
)

# ---------------------------------------------------------------------------
# 导购/售后分路、planner、fallback 指标
# ---------------------------------------------------------------------------
PLANNER_PLANS = Counter(
    "agent_planner_plans",
    "planner 成功产出的计划（goal + 工具序列）",
    ["goal", "tools"],
)
PLANNER_TOOL_SELECTED = Counter(
    "agent_planner_tool_selected",
    "planner 选中工具次数",
    ["goal", "tool"],
)
PLANNER_INVALID = Counter(
    "agent_planner_invalid",
    "planner 输出非法/校验失败次数（reason 为归因类别）",
    ["goal", "reason"],
)
PLANNER_ROUTING_MISMATCH = Counter(
    "agent_planner_routing_mismatch",
    "planner 工具与 goal 家族明显不匹配次数（选错工具信号）",
    ["goal", "tool", "family"],
)
TURNS = Counter(
    "agent_turns",
    "Agent 对话轮次终态",
    ["goal", "status", "legacy"],
)
FALLBACKS = Counter(
    "agent_fallbacks",
    "Agent fallback 次数（按 goal/failure_code/stage）",
    ["goal", "failure_code", "stage"],
)
ROUTE_RETRIES = Counter(
    "agent_route_retries",
    "路由层重试/兜底触发次数（tool_miss / ungrounded / 其他）",
    ["route", "reason"],
)
INTENT_ROUTE_DECISIONS = Counter(
    "agent_intent_route_decisions",
    "三层意图路由决策次数（layer=rule/embedding/embedding_llm/router_error；outcome=route/clarify）",
    ["layer", "agent", "outcome"],
)
INTENT_ROUTE_DURATION = Histogram(
    "agent_intent_route_duration_seconds",
    "意图路由整体耗时（按命中层）",
    ["layer"],
    buckets=(0.001, 0.005, 0.01, 0.03, 0.05, 0.1, 0.25, 0.5, 1.0, 2.0, 5.0),
)
INTENT_ROUTE_CONFIDENCE = Histogram(
    "agent_intent_route_confidence",
    "意图路由置信度分布",
    buckets=(0.0, 0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9, 1.0),
)
DAG_TASKS = Counter(
    "agent_dag_tasks",
    "动态 DAG 任务结果计数（只读执行、部分成功、失败、依赖阻塞）",
    ["agent", "tool", "status"],
)
DAG_TASK_DURATION = Histogram(
    "agent_dag_task_duration_seconds",
    "动态 DAG 任务执行耗时，包含绑定/试算汇合时间，不包含前驱等待",
    ["agent", "tool", "status"],
    buckets=(0.001, 0.005, 0.01, 0.05, 0.1, 0.25, 0.5, 1, 2, 5, 10, 20, 40),
)
AGENT_WRITES = Counter(
    "agent_write_actions",
    "Agent 写动作执行结果（Tier A 直写 / Tier B 确认后写）",
    ["action", "execution", "risk", "outcome", "error_code"],
)

# ---------------------------------------------------------------------------
# 政策索引健康
# ---------------------------------------------------------------------------
POLICY_INDEX_AVAILABLE = Gauge(
    "agent_policy_index_available",
    "当前政策向量索引是否包含当前 policy_version 且可用（1=可用，0=不可用）",
    ["policy_version"],
)
POLICY_INDEX_CHECK_DURATION = Histogram(
    "agent_policy_index_check_duration_seconds",
    "政策索引健康检查耗时",
    buckets=(0.01, 0.05, 0.1, 0.25, 0.5, 1.0, 2.0, 5.0),
)

STATIC_JAVA_PATHS = {
    "/internal/orders",
    "/internal/orders/preview",
    "/internal/products/rebackSearch",
    "/internal/products/search",
    "/internal/products/all",
    "/internal/aftersales",
    "/internal/aftersales/precheck",
    "/internal/coupons/mine",
    "/internal/coupons/available",
    "/internal/cart",
    "/internal/favorites",
    "/internal/addresses",
}


def normalize_java_path(path: str) -> str:
    """把带订单号/商品 id/售后单号的路径压成低基数模板，避免指标标签爆炸/PII。"""
    p = str(path or "").split("?", 1)[0]
    if p in STATIC_JAVA_PATHS:
        return p
    if re.fullmatch(r"/internal/orders/[^/]+", p):
        return "/internal/orders/{orderNo}"
    if re.fullmatch(r"/internal/aftersales/[^/]+", p):
        return "/internal/aftersales/{ticketNo}"
    if re.fullmatch(r"/internal/products/\d+", p):
        return "/internal/products/{productId}"
    if re.fullmatch(r"/internal/products/\d+/review", p):
        return "/internal/products/{productId}/review"
    if re.fullmatch(r"/internal/conversations/\d+/context", p):
        return "/internal/conversations/{conversationId}/context"
    return "/internal/{unknown}"


def extract_java_error_code(detail, status_code: int | None = None) -> str:
    """从错误 detail（如 'http=400 code=40006'）提取 Java 业务码；无码时返回状态码/transport。"""
    text = str(detail or "")
    match = re.search(r"code=([A-Za-z0-9_]+)", text)
    if match and match.group(1) not in ("None", "null"):
        return match.group(1)
    if status_code:
        return str(status_code)
    return "transport"


def render_metrics() -> tuple[bytes, str]:
    return generate_latest(), CONTENT_TYPE_LATEST


def observe_after_sale_precheck(*, decision: str | None, reason_code: str | None,
                                matched_rule_id: str | None, policy_version: str | None,
                                missing_fields: list[str] | None, duration_s: float) -> None:
    version = str(policy_version or "unknown")
    PRECHECK_TOTAL.labels(
        decision=str(decision or "error"),
        reason_code=str(reason_code or "UNKNOWN")[:64],
        matched_rule_id=str(matched_rule_id or "none"),
        policy_version=version[:64],
    ).inc()
    PRECHECK_DURATION.observe(max(0.0, float(duration_s)))
    for fact in sorted(set(str(f) for f in (missing_fields or []) if f)):
        PRECHECK_MISSING_FACT.labels(fact=fact[:128], policy_version=version[:64]).inc()


def observe_policy_rag(*, query: str, policy_version: str | None, clauses: list[dict] | None,
                       embed_ms: float | None, milvus_ms: float | None, total_ms: float,
                       outcome: str, error: str | None = None) -> None:
    version = str(policy_version or "unknown")
    RAG_REQUESTS.labels(outcome=outcome, policy_version=version[:64]).inc()
    if embed_ms is not None:
        RAG_DURATION.labels(phase="embedding").observe(max(0.0, embed_ms / 1000.0))
    if milvus_ms is not None:
        RAG_DURATION.labels(phase="milvus").observe(max(0.0, milvus_ms / 1000.0))
    RAG_DURATION.labels(phase="total").observe(max(0.0, total_ms / 1000.0))
    scores: list[float] = []
    rule_ids: list[str] = []
    for clause in clauses or []:
        if not isinstance(clause, dict):
            continue
        rid = str(clause.get("rule_id") or "unknown")
        rule_ids.append(rid)
        RAG_RULE_HITS.labels(rule_id=rid[:64], policy_version=version[:64]).inc()
        try:
            scores.append(float(clause.get("score")))
        except (TypeError, ValueError):
            pass
    if clauses:
        RAG_CLAUSES_RETURNED.observe(len(clauses))
        if scores:
            RAG_TOP_SCORE.observe(max(scores))
    log.info(
        "rag_metrics query=%r policy_version=%s outcome=%s top_score=%s rules=%s "
        "embedding_ms=%s milvus_ms=%s total_ms=%.1f error=%s",
        str(query or "")[:200], version, outcome,
        None if not scores else round(max(scores), 4), rule_ids,
        None if embed_ms is None else round(embed_ms, 1),
        None if milvus_ms is None else round(milvus_ms, 1),
        round(total_ms, 1), (error or "")[:200],
    )


def observe_java_request(*, tool: str, method: str, path: str, status_code: int,
                         error_code: str, outcome: str, duration_s: float) -> None:
    template = normalize_java_path(path)
    JAVA_REQUESTS.labels(
        tool=tool[:64], method=method.upper(), path=template, status=str(status_code),
        error_code=error_code[:32], outcome=outcome[:32],
    ).inc()
    JAVA_DURATION.labels(tool=tool[:64], path=template).observe(max(0.0, float(duration_s)))


def observe_tool_result(*, tool: str, content: str, duration_s: float) -> str:
    ok = True
    error_code = "none"
    try:
        payload = json.loads(content) if isinstance(content, str) else content
    except Exception:
        payload = None
    if isinstance(payload, dict) and payload.get("ok") is False:
        ok = False
        error_code = str(payload.get("error_code") or "error")
    outcome = "ok" if ok else error_code
    TOOL_CALLS.labels(tool=tool[:64], outcome=outcome[:64]).inc()
    TOOL_DURATION.labels(tool=tool[:64]).observe(max(0.0, float(duration_s)))
    return outcome


def observe_tool_exception(*, tool: str, duration_s: float) -> str:
    TOOL_CALLS.labels(tool=tool[:64], outcome="exception").inc()
    TOOL_DURATION.labels(tool=tool[:64]).observe(max(0.0, float(duration_s)))
    return "exception"


def observe_planner_plan(*, goal: str, steps: list[dict]) -> None:
    tools = [str(s.get("tool")) for s in (steps or []) if isinstance(s, dict)]
    PLANNER_PLANS.labels(goal=str(goal or "unknown"), tools=",".join(tools) or "none").inc()
    for t in tools:
        PLANNER_TOOL_SELECTED.labels(goal=str(goal or "unknown"), tool=t).inc()


def observe_planner_invalid(*, goal: str, reason: str) -> None:
    PLANNER_INVALID.labels(goal=str(goal or "unknown"), reason=str(reason or "unknown")[:64]).inc()


def observe_routing_mismatch(*, goal: str, tool: str, family: str) -> None:
    PLANNER_ROUTING_MISMATCH.labels(
        goal=str(goal or "unknown"), tool=str(tool), family=str(family),
    ).inc()


def observe_turn(*, goal: str, status: str, failure_code: str | None = None,
                 legacy: bool = False) -> None:
    TURNS.labels(
        goal=str(goal or "unknown"), status=str(status or "UNKNOWN"),
        legacy="true" if legacy else "false",
    ).inc()


def observe_fallback(*, goal: str, failure_code: str, stage: str) -> None:
    FALLBACKS.labels(
        goal=str(goal or "unknown"), failure_code=str(failure_code or "unknown")[:64],
        stage=str(stage or "fallback")[:32],
    ).inc()


def observe_retry(*, route: str, reason: str) -> None:
    ROUTE_RETRIES.labels(route=str(route), reason=str(reason)[:64]).inc()


def observe_intent_route(*, layer: str, agent: str, outcome: str,
                         confidence: float, duration_s: float) -> None:
    INTENT_ROUTE_DECISIONS.labels(
        layer=str(layer or "unknown")[:32],
        agent=str(agent or "none")[:64],
        outcome=str(outcome or "unknown")[:16],
    ).inc()
    INTENT_ROUTE_DURATION.labels(layer=str(layer or "unknown")[:32]).observe(
        max(0.0, float(duration_s)))
    try:
        INTENT_ROUTE_CONFIDENCE.observe(max(0.0, min(1.0, float(confidence))))
    except (TypeError, ValueError):
        pass


def observe_agent_write(*, action: str, execution: str, risk: str,
                        outcome: str, error_code: str | None = None) -> None:
    AGENT_WRITES.labels(
        action=str(action or "unknown")[:64],
        execution=str(execution or "unknown")[:32],
        risk=str(risk or "unknown")[:16],
        outcome=str(outcome or "unknown")[:16],
        error_code=str(error_code or "none")[:64],
    ).inc()


def observe_policy_index(*, available: bool, policy_version: str, duration_s: float) -> None:
    version = str(policy_version or "unknown")
    try:
        POLICY_INDEX_AVAILABLE.clear()
    except Exception:
        pass
    POLICY_INDEX_AVAILABLE.labels(policy_version=version[:64]).set(1 if available else 0)
    POLICY_INDEX_CHECK_DURATION.observe(max(0.0, float(duration_s)))
