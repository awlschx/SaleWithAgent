# -*- coding: utf-8 -*-
"""可观测性统一门面：Prometheus 打点 + 进程内滚动窗口告警 + 政策索引健康检查。

业务代码只调用本模块的 record_* / refresh_policy_index_and_alerts，
避免在工具/节点里散落指标名与窗口 kind 字符串。
"""
from __future__ import annotations

import asyncio
import time

from app import alerts, metrics
from app.benchmark_timing import emit
from app.after_sale_rules import PolicyConfigError, get_policy
from app.logging import log
from app.policy_rag import policy_index_status

PRODUCT_TOOLS = frozenset({
    "search_products", "get_product_detail", "get_review_summary", "get_product_reviews",
})
PRODUCT_GOALS = frozenset({"search", "detail", "review", "compare"})
AFTER_SALE_TOOLS = frozenset({
    "search_after_sale_policy", "precheck_after_sale", "list_my_after_sales", "get_after_sale_detail",
})
SERVICE_GOALS = frozenset({"order", "coupon", "preview", "cart", "favorite", "address"})


def record_after_sale_precheck(*, result: dict, policy_version: str | None,
                               duration_s: float, missing_fields: list[str] | None = None,
                               error: bool = False) -> None:
    metrics.observe_after_sale_precheck(
        decision="error" if error else result.get("decision"),
        reason_code=("UPSTREAM_ERROR" if error else result.get("reason_code")),
        matched_rule_id=None if error else result.get("matched_rule_id"),
        policy_version=policy_version,
        missing_fields=missing_fields if missing_fields is not None else result.get("missing_fields"),
        duration_s=duration_s,
    )


def record_policy_rag(*, query: str, policy_version: str | None,
                      clauses: list[dict] | None, embed_ms: float | None,
                      milvus_ms: float | None, total_ms: float,
                      outcome: str, error: str | None = None) -> None:
    metrics.observe_policy_rag(
        query=query, policy_version=policy_version, clauses=clauses,
        embed_ms=embed_ms, milvus_ms=milvus_ms, total_ms=total_ms,
        outcome=outcome, error=error,
    )
    window = alerts.get_event_window()
    if outcome == "ok":
        window.record("rag_ok")
    elif outcome == "empty":
        window.record("rag_empty")
    else:
        window.record("rag_error")


def record_java_call(*, tool: str, method: str, path: str, status_code: int,
                     error_code: str, outcome: str, duration_s: float) -> None:
    metrics.observe_java_request(
        tool=tool, method=method, path=path, status_code=status_code,
        error_code=error_code, outcome=outcome, duration_s=duration_s,
    )


def record_tool_result(*, tool: str, content: str, duration_s: float) -> str:
    outcome = metrics.observe_tool_result(tool=tool, content=content, duration_s=duration_s)
    emit("tool", tool=tool, duration_ms=duration_s * 1000, outcome=outcome)
    alerts.get_event_window().record("tool_ok" if outcome == "ok" else "tool_error")
    if outcome != "ok":
        log.warning("tool_metrics tool=%s outcome=%s duration_ms=%.1f",
                    tool, outcome, duration_s * 1000.0)
    return outcome


def record_tool_exception(*, tool: str, duration_s: float) -> None:
    metrics.observe_tool_exception(tool=tool, duration_s=duration_s)
    emit("tool", tool=tool, duration_ms=duration_s * 1000, outcome="exception")
    alerts.get_event_window().record("tool_error")


def record_planner_plan(*, goal: str, steps: list[dict]) -> None:
    metrics.observe_planner_plan(goal=goal, steps=steps)
    emit("planner_plan", goal=str(goal or "unknown"), tools=[str(s.get("tool")) for s in steps if isinstance(s, dict)])
    alerts.get_event_window().record("planner_ok")
    goal = str(goal or "unknown")
    for step in steps or []:
        if not isinstance(step, dict):
            continue
        tool = str(step.get("tool"))
        family = None
        if goal == "after_sale" and tool in PRODUCT_TOOLS:
            family = "product_tool_for_after_sale"
        elif goal in PRODUCT_GOALS and tool in AFTER_SALE_TOOLS:
            family = "after_sale_tool_for_product_goal"
        elif goal in SERVICE_GOALS and tool in PRODUCT_TOOLS:
            family = "product_tool_for_service_goal"
        elif goal in SERVICE_GOALS and tool in AFTER_SALE_TOOLS:
            family = "after_sale_tool_for_other_service_goal"
        if family:
            metrics.observe_routing_mismatch(goal=goal, tool=tool, family=family)
            log.warning("planner_route_mismatch goal=%s tool=%s family=%s", goal, tool, family)


def record_planner_invalid(*, goal: str, reason: str) -> None:
    metrics.observe_planner_invalid(goal=goal, reason=reason)
    emit("planner_invalid", goal=str(goal), reason=str(reason))
    alerts.get_event_window().record("planner_invalid")


def record_turn(*, goal: str, status: str, failure_code: str | None = None,
                legacy: bool = False) -> None:
    metrics.observe_turn(goal=goal, status=status, failure_code=failure_code, legacy=legacy)
    emit("turn", goal=str(goal), status=str(status), failure_code=str(failure_code) if failure_code else None)
    alerts.get_event_window().record("turn")


def record_fallback(*, goal: str, failure_code: str, stage: str) -> None:
    metrics.observe_fallback(goal=goal, failure_code=failure_code, stage=stage)
    emit("fallback", goal=str(goal), failure_code=str(failure_code), stage=str(stage))
    alerts.get_event_window().record("fallback")


def record_retry(*, route: str, reason: str) -> None:
    metrics.observe_retry(route=route, reason=reason)


def record_intent_route(*, layer: str, agent: str, outcome: str,
                        confidence: float, duration_s: float) -> None:
    metrics.observe_intent_route(
        layer=layer, agent=agent, outcome=outcome,
        confidence=confidence, duration_s=duration_s,
    )
    emit("intent_route", layer=str(layer), agent=str(agent), outcome=str(outcome),
         confidence=float(confidence), duration_ms=duration_s * 1000)


def record_dag_task(*, agent: str, tool: str, status: str, duration_s: float) -> None:
    metrics.DAG_TASKS.labels(agent=agent, tool=tool, status=status).inc()
    if status != "blocked":
        metrics.DAG_TASK_DURATION.labels(agent=agent, tool=tool, status=status).observe(duration_s)
    emit("dag_task", agent=agent, tool=tool, status=status, duration_ms=duration_s * 1000)


def record_agent_write(*, action: str, execution: str, risk: str,
                       outcome: str, error_code: str | None = None) -> None:
    metrics.observe_agent_write(
        action=action, execution=execution, risk=risk,
        outcome=outcome, error_code=error_code,
    )


def record_policy_index(*, status: dict, duration_s: float) -> None:
    metrics.observe_policy_index(
        available=bool(status.get("available")),
        policy_version=str(status.get("policy_version") or "unknown"),
        duration_s=duration_s,
    )


async def refresh_policy_index_and_alerts() -> tuple[dict, dict]:
    """检查政策索引版本并评估告警；启动/周期任务/健康端点共用。"""
    started = time.monotonic()
    try:
        policy = get_policy()
        version = policy.policy_version
        status = await asyncio.to_thread(policy_index_status, version)
    except PolicyConfigError as e:
        version = "unknown"
        status = {"available": False, "policy_version": version, "rows": 0,
                  "reason": f"policy config invalid: {e}"}
    except Exception as e:
        version = "unknown"
        status = {"available": False, "policy_version": version, "rows": 0,
                  "reason": f"{type(e).__name__}: {e}"}
    duration_s = time.monotonic() - started
    record_policy_index(status=status, duration_s=duration_s)
    snapshot = alerts.get_alert_monitor().evaluate(policy_status=status)
    if status.get("available"):
        log.info("policy index ready version=%s rows=%s duration_ms=%.1f",
                 status.get("policy_version"), status.get("rows"), duration_s * 1000.0)
    else:
        log.warning("policy index unavailable version=%s reason=%s; run `python -m app.create_policy_milvus`",
                    status.get("policy_version"), status.get("reason"))
    return status, snapshot


async def alert_monitor_loop() -> None:
    """后台周期检查政策索引与滚动窗口告警；被取消时正常退出。

    启动时 lifespan 已同步刷新过一次，这里先等待一个扫描周期，避免重复检查/重复日志。
    """
    while True:
        interval = max(1.0, alerts.AlertConfig.from_env().scan_s)
        await asyncio.sleep(interval)
        try:
            await refresh_policy_index_and_alerts()
        except asyncio.CancelledError:
            raise
        except Exception as e:
            log.warning("alert monitor scan failed: %r", e)


def current_alert_snapshot() -> dict | None:
    return alerts.get_alert_monitor().snapshot()
