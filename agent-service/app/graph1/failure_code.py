# -*- coding: utf-8 -*-
"""多 Agent 工作流（app/graph1）的失败码 FailureCode 与兜底文案映射。

约定：
1. 业务失败/终态只使用本模块的 FailureCode，禁止在节点里散落魔法字符串；
2. state["failure_code"] 存 FailureCode.value（字符串），便于 JSON / checkpointer 序列化；
3. 本模块只依赖标准库，可被 graph1 节点、路由层与单测导入（不依赖网络/LLM/配置）；
4. 规则校验节点的 violation 可能是字符串（如 "unknown_id:1203"）或
   dict（{"code": "constraint_unsatisfied", "detail": "..."}），
   统一通过 failure_code_from_violation(s) 归并为最终失败码。
"""
from __future__ import annotations

from enum import Enum
from typing import Any, Iterable, Mapping


class FailureCode(str, Enum):
    """最终失败码（稳定字符串，前端/日志/评测按此聚合）。"""

    FABRICATION = "fabrication"                         # 回答未溯源/编造（verify_answer）
    AFTER_SALE_ANSWER_INVALID = "after_sale_answer_invalid"  # 售后回答与 evidence/规则不一致（verify_answer）
    UI_ACTION_ANSWER_INVALID = "ui_action_answer_invalid"  # UI 操作引导回答与 handoff 约束不一致（verify_answer）
    CONSTRAINT_UNSATISFIED = "constraint_unsatisfied"   # 重规划后仍不满足硬约束
    EMPTY_RESULT = "empty_result"                       # 重规划后仍无结果
    TOOL_ERROR = "tool_error"                           # 工具/上游检索失败
    TIMEOUT = "timeout"                                 # 整轮预算/LLM 请求超时
    PLANNER_INVALID = "planner_invalid"                 # Plan 生成/校验失败
    PARSER_INVALID = "parser_invalid"                   # Intent 解析/结构化输出失败
    UPSTREAM_ERROR = "upstream_error"                   # 其他上游（LLM/Java）异常
    MAX_ROUNDS = "max_rounds"                           # 步骤/重规划轮数用尽
    INTERNAL_ERROR = "internal_error"                   # 意外内部错误

    def __str__(self) -> str:
        return self.value


DEFAULT_FALLBACK_MESSAGE = "助手暂时不可用，请稍后再试。"

# 订单/售后客服类目标（2026-12-20 新增）：这些目标下的工具失败不该复用“商品检索暂时不可用”的文案。
SERVICE_GOALS: frozenset[str] = frozenset({
    "order", "coupon", "preview", "cart", "favorite", "address", "after_sale",
})
SERVICE_TOOL_ERROR_MESSAGE = "查询服务暂时不可用，请稍后再试。"

# 每个失败码对应的用户可见兜底文案（确定性映射，不调 LLM）。
# 文案与现有路由常量保持一致：
#   FABRICATION       = chat.py::FABRICATION_FALLBACK
#   TIMEOUT           = turn_budget.py::TURN_TIMEOUT_FALLBACK
#   TOOL_ERROR        = tools.py 工具外层异常文案
FALLBACK_MESSAGES: dict[FailureCode, str] = {
    FailureCode.FABRICATION: "商品检索暂时异常，请稍后再试。",
    FailureCode.AFTER_SALE_ANSWER_INVALID: "售后信息核验异常，请稍后再试或联系平台人工客服。",
    FailureCode.UI_ACTION_ANSWER_INVALID: "操作引导信息校验异常，请稍后再试。",
    FailureCode.CONSTRAINT_UNSATISFIED: "没有找到完全符合条件的商品，请调整预算或筛选条件后重试。",
    FailureCode.EMPTY_RESULT: "没有找到符合条件的商品，请调整关键词或预算后再试。",
    FailureCode.TOOL_ERROR: "商品检索暂时不可用，请稍后再试。",
    FailureCode.TIMEOUT: "本轮响应超时，请稍后再试。",
    FailureCode.PLANNER_INVALID: "助手暂时不可用，请稍后再试。",
    FailureCode.PARSER_INVALID: "助手暂时不可用，请稍后再试。",
    FailureCode.UPSTREAM_ERROR: "助手暂时不可用，请稍后再试。",
    FailureCode.MAX_ROUNDS: "助手暂时不可用，请稍后再试。",
    FailureCode.INTERNAL_ERROR: "助手暂时不可用，请稍后再试。",
}

# 规则门产出的 violation code（允许带 ":detail" 后缀，如 unknown_id:1203）→ 最终失败码。
# 不在表里的（如 needs_clarification）不是失败，映射结果为 None。
VIOLATION_TO_FAILURE_CODE: dict[str, FailureCode] = {
    # verify_answer / 编造溯源
    "fabrication": FailureCode.FABRICATION,
    "unknown_id": FailureCode.FABRICATION,
    "price_mismatch": FailureCode.FABRICATION,
    "ungrounded_price_list": FailureCode.FABRICATION,
    "ungrounded_claims": FailureCode.FABRICATION,
    # 售后回答硬校验（after_sale_answer_guard）
    "after_sale_answer_invalid": FailureCode.AFTER_SALE_ANSWER_INVALID,
    # UI 操作交接回答硬校验（ui_action_answer_guard）
    "ui_action_answer_invalid": FailureCode.UI_ACTION_ANSWER_INVALID,
    # verify_evidence / 检索约束
    "constraint_unsatisfied": FailureCode.CONSTRAINT_UNSATISFIED,
    "constraint_violation": FailureCode.CONSTRAINT_UNSATISFIED,
    "empty_result": FailureCode.EMPTY_RESULT,
    "no_result": FailureCode.EMPTY_RESULT,
    "tool_error": FailureCode.TOOL_ERROR,
    "tool_failed": FailureCode.TOOL_ERROR,
    # 超时/预算
    "timeout": FailureCode.TIMEOUT,
    "turn_timeout": FailureCode.TIMEOUT,
    "budget_exhausted": FailureCode.TIMEOUT,
    # parser / planner
    "parser_invalid": FailureCode.PARSER_INVALID,
    "intent_invalid": FailureCode.PARSER_INVALID,
    "invalid_intent": FailureCode.PARSER_INVALID,
    "planner_invalid": FailureCode.PLANNER_INVALID,
    "plan_invalid": FailureCode.PLANNER_INVALID,
    "invalid_plan": FailureCode.PLANNER_INVALID,
    # 轮数
    "max_rounds": FailureCode.MAX_ROUNDS,
    "replan_exhausted": FailureCode.MAX_ROUNDS,
    # 其他
    "upstream_error": FailureCode.UPSTREAM_ERROR,
    "upstream_failed": FailureCode.UPSTREAM_ERROR,
    "internal_error": FailureCode.INTERNAL_ERROR,
}

# 同一组 violations 同时命中多个失败码时的优先级（越靠前越优先）。
_FAILURE_PRIORITY: tuple[FailureCode, ...] = (
    FailureCode.INTERNAL_ERROR,
    FailureCode.UPSTREAM_ERROR,
    FailureCode.TOOL_ERROR,
    FailureCode.TIMEOUT,
    FailureCode.PLANNER_INVALID,
    FailureCode.PARSER_INVALID,
    FailureCode.FABRICATION,
    FailureCode.AFTER_SALE_ANSWER_INVALID,
    FailureCode.UI_ACTION_ANSWER_INVALID,
    FailureCode.CONSTRAINT_UNSATISFIED,
    FailureCode.EMPTY_RESULT,
    FailureCode.MAX_ROUNDS,
)


def coerce_failure_code(value: FailureCode | str | None) -> FailureCode | None:
    """FailureCode/字符串归一化；None 或未知值返回 None。"""
    if value is None:
        return None
    if isinstance(value, FailureCode):
        return value
    try:
        return FailureCode(str(value).strip())
    except ValueError:
        return None


def fallback_message(code: FailureCode | str | None, goal: str | None = None) -> str:
    """失败码 → 用户兜底文案；未知/None 时用通用文案，保证总有可展示内容。

    goal 属于订单/售后客服类且失败码为 TOOL_ERROR 时，返回查询服务文案，
    避免查订单失败时告诉用户“商品检索暂时不可用”。
    """
    normalized = coerce_failure_code(code)
    if normalized is None:
        return DEFAULT_FALLBACK_MESSAGE
    if goal in SERVICE_GOALS and normalized is FailureCode.TOOL_ERROR:
        return SERVICE_TOOL_ERROR_MESSAGE
    return FALLBACK_MESSAGES.get(normalized, DEFAULT_FALLBACK_MESSAGE)


def _normalize_violation_code(violation: Any) -> str | None:
    if violation is None:
        return None
    if isinstance(violation, Mapping):
        raw = violation.get("code")
    else:
        raw = violation
    if raw is None:
        return None
    if isinstance(raw, FailureCode):
        return raw.value
    text = str(raw).strip()
    if not text:
        return None
    # "unknown_id:1203" → "unknown_id"；"price-mismatch" → "price_mismatch"
    return text.split(":", 1)[0].strip().lower().replace("-", "_") or None


def failure_code_from_violation(violation: Any) -> FailureCode | None:
    """单条 violation → FailureCode；未知或非失败类（如 needs_clarification）返回 None。"""
    code = _normalize_violation_code(violation)
    if code is None:
        return None
    mapped = VIOLATION_TO_FAILURE_CODE.get(code)
    if mapped is not None:
        return mapped
    return coerce_failure_code(code)


def failure_code_from_violations(
    violations: Iterable[Any] | None,
    *,
    default: FailureCode | None = None,
) -> FailureCode | None:
    """从一组 violations 中选最终 failure_code（按 _FAILURE_PRIORITY 取最高优先）。

    violations 可以是字符串、dict({"code": ...})、或它们的混合；为空/全部未知时返回 default。
    """
    found: set[FailureCode] = set()
    for violation in violations or ():
        code = failure_code_from_violation(violation)
        if code is not None:
            found.add(code)
    if not found:
        return default
    for code in _FAILURE_PRIORITY:
        if code in found:
            return code
    return default


def is_timeout_exception(exc: BaseException) -> bool:
    """沿 cause/context 链识别超时异常（TimeoutError / httpx、openai 的 Timeout 类）。"""
    seen: set[int] = set()
    cur: BaseException | None = exc
    while cur is not None and id(cur) not in seen:
        seen.add(id(cur))
        if isinstance(cur, TimeoutError):
            return True
        if "timeout" in type(cur).__name__.lower():
            return True
        cur = cur.__cause__ or cur.__context__
    return False


def failure_code_from_exception(exc: BaseException) -> FailureCode:
    """异常 → FailureCode：超时 → TIMEOUT，其余按上游异常处理。"""
    return FailureCode.TIMEOUT if is_timeout_exception(exc) else FailureCode.UPSTREAM_ERROR


__all__ = [
    "FailureCode",
    "DEFAULT_FALLBACK_MESSAGE",
    "FALLBACK_MESSAGES",
    "SERVICE_GOALS",
    "SERVICE_TOOL_ERROR_MESSAGE",
    "VIOLATION_TO_FAILURE_CODE",
    "coerce_failure_code",
    "fallback_message",
    "failure_code_from_violation",
    "failure_code_from_violations",
    "is_timeout_exception",
    "failure_code_from_exception",
]
