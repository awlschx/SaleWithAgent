# -*- coding: utf-8 -*-
"""售后政策：规则 schema（Pydantic）+ 结构化规则引擎（确定性三值逻辑）。

设计取舍：
- 约束文件是一份**可版本化的结构化规则文件**（app/policies/after_sale_policy.yaml），
  同一份文件渲染出可读条款用于 RAG 检索/解释（见 app/policy_rag.py）；
- 资格判定只读规则条件，不让 embedding 相似度或 LLM 参与最终判定；
- 条件求值采用三值逻辑 TRUE / FALSE / UNKNOWN：事实缺失时不猜，规则结果为 UNKNOWN；
  按 priority 从高到低首个 TRUE 的规则生效；没有 TRUE 但有 UNKNOWN 时返回 need_info；
  否则走 defaults（本政策为 ineligible +「不好意思，不允许退货」）；
- 规则文件可独立单测；版本号必须与 Java app.after-sale.policy-version 对齐；
- 生产 precheck 的资格结论以 Java 规则元数据引擎（/internal/aftersales/precheck）为权威，
  Python 结构化规则用于回归评测、RAG/条款解释以及旧版 Java 缺少结论字段时的兼容回退。
"""
from __future__ import annotations

import os
import threading
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Literal
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

import yaml
from pydantic import BaseModel, ConfigDict, Field, ValidationError, field_validator, model_validator

DEFAULT_POLICY_PATH = Path(__file__).resolve().parent / "policies" / "after_sale_policy.yaml"

ConditionOp = Literal[
    "eq", "ne", "in", "not_in", "lte", "lt", "gte", "gt", "is_null", "is_not_null",
]
Decision = Literal["eligible", "ineligible", "need_info", "manual_review"]

TRUE = "true"
FALSE = "false"
UNKNOWN = "unknown"

# 事实路径 → 面向用户的中文信息项。回复中只能出现这里的描述或引擎生成的提问，
# 禁止把 order.status / order.receive_time / request.after_sale_type 等后端字段名展示给用户。
FACT_LABELS = {
    "order.status": "订单当前状态",
    "order.order_type": "订单类型（普通订单还是秒杀订单）",
    "order.receive_time": "订单签收时间",
    "hours_since_receive": "订单签收时间",
    "request.after_sale_type": "售后类型（仅退款还是退货退款）",
    "order.after_sale_active": "订单当前是否有进行中的售后",
    "order.ship_time": "订单发货时间",
    "order.created_at": "订单下单时间",
    "order.paid_at": "订单支付时间",
}


def describe_missing_facts(fields: list[str] | set[str] | None) -> list[str]:
    """把缺失的事实在路径翻译成用户能看懂的中文信息项（去重、顺序稳定）。"""
    out: list[str] = []
    for raw in fields or []:
        label = FACT_LABELS.get(str(raw), "其他订单信息")
        if label not in out:
            out.append(label)
    return out


class PolicyConfigError(RuntimeError):
    """规则文件缺失、YAML 非法或不符合 schema。"""


class PolicyNotEffectiveError(PolicyConfigError):
    """当前时间不在规则文件生效窗口内。"""


class Condition(BaseModel):
    """规则条件树：all / any / not / 叶子条件（fact+op+value）四选一。"""

    model_config = ConfigDict(extra="forbid", populate_by_name=True)

    all: list["Condition"] | None = None
    any: list["Condition"] | None = None
    not_: "Condition | None" = Field(default=None, alias="not")
    fact: str | None = None
    op: ConditionOp | None = None
    value: Any = None

    @model_validator(mode="after")
    def _validate_form(self) -> "Condition":
        has_all = self.all is not None
        has_any = self.any is not None
        has_not = self.not_ is not None
        has_leaf = self.fact is not None or self.op is not None or self.value is not None
        if sum([has_all, has_any, has_not, has_leaf]) != 1:
            raise ValueError("条件必须且只能是 all / any / not / 叶子条件之一")
        if has_all and not self.all:
            raise ValueError("all 条件不能是空列表")
        if has_any and not self.any:
            raise ValueError("any 条件不能是空列表")
        if has_leaf:
            if not self.fact or not self.fact.strip():
                raise ValueError("叶子条件缺少 fact")
            if self.op is None:
                raise ValueError("叶子条件缺少 op")
            if self.op in ("in", "not_in") and not isinstance(self.value, list):
                raise ValueError(f"op={self.op} 的 value 必须是列表")
            if self.op in ("lte", "lt", "gte", "gt"):
                if isinstance(self.value, bool) or not isinstance(self.value, (int, float)):
                    raise ValueError(f"op={self.op} 的 value 必须是数字")
            if self.op in ("is_null", "is_not_null") and self.value is not None:
                raise ValueError(f"op={self.op} 不应设置 value")
        return self


Condition.model_rebuild()


class DefaultDecision(BaseModel):
    model_config = ConfigDict(extra="forbid")

    decision: Decision
    reason_code: str = Field(min_length=1, max_length=64)
    message: str = Field(min_length=1, max_length=500)
    citation: str = Field(default="", max_length=2000)
    guidance: str = Field(default="", max_length=1000)


class Rule(BaseModel):
    model_config = ConfigDict(extra="forbid")

    id: str = Field(pattern=r"^[A-Za-z0-9_-]{1,64}$")
    title: str = Field(min_length=1, max_length=200)
    priority: int = 0
    when: Condition
    decision: Decision
    reason_code: str = Field(min_length=1, max_length=64)
    message: str = Field(min_length=1, max_length=500)
    citation: str = Field(min_length=1, max_length=2000)
    guidance: str = Field(default="", max_length=1000)
    enabled: bool = True


class PolicyDocument(BaseModel):
    model_config = ConfigDict(extra="forbid")

    schema_version: Literal[1]
    policy_id: str = Field(min_length=1, max_length=64)
    policy_version: str = Field(pattern=r"^[A-Za-z0-9._-]{1,64}$")
    effective_from: datetime
    effective_until: datetime | None = None
    timezone: str = "Asia/Shanghai"
    defaults: DefaultDecision
    rules: list[Rule]

    @field_validator("timezone")
    @classmethod
    def _valid_timezone(cls, v: str) -> str:
        try:
            ZoneInfo(v)
        except (ZoneInfoNotFoundError, ValueError) as e:
            raise ValueError(f"未知时区: {v!r}") from e
        return v

    @model_validator(mode="after")
    def _validate_rules(self) -> "PolicyDocument":
        if not self.rules:
            raise ValueError("规则文件至少需要一条 rule")
        ids = [r.id for r in self.rules]
        if len(ids) != len(set(ids)):
            dup = sorted({x for x in ids if ids.count(x) > 1})
            raise ValueError(f"规则 id 重复: {dup}")
        return self


def policy_path() -> Path:
    raw = os.environ.get("AFTER_SALE_POLICY_FILE", "").strip()
    return Path(raw).expanduser() if raw else DEFAULT_POLICY_PATH


def load_policy(path: str | Path | None = None) -> PolicyDocument:
    """读取并校验规则文件；任何配置问题抛 PolicyConfigError（fail closed）。"""
    p = Path(path).expanduser() if path is not None else policy_path()
    try:
        raw = p.read_text(encoding="utf-8")
    except OSError as e:
        raise PolicyConfigError(f"无法读取售后政策文件 {p}: {e}") from e
    try:
        data = yaml.safe_load(raw)
    except yaml.YAMLError as e:
        raise PolicyConfigError(f"售后政策 YAML 解析失败: {e}") from e
    if not isinstance(data, dict):
        raise PolicyConfigError("售后政策文件顶层必须是对象")
    try:
        return PolicyDocument.model_validate(data)
    except ValidationError as e:
        raise PolicyConfigError(f"售后政策 schema 校验失败: {e}") from e


_policy_cache_lock = threading.Lock()
_policy_cache: dict[str, tuple[int, PolicyDocument]] = {}


def get_policy() -> PolicyDocument:
    """按文件 mtime 缓存的当前政策；文件改动后自动重载。"""
    p = policy_path()
    try:
        mtime = p.stat().st_mtime_ns
    except OSError as e:
        raise PolicyConfigError(f"无法访问售后政策文件 {p}: {e}") from e
    key = str(p.resolve())
    with _policy_cache_lock:
        cached = _policy_cache.get(key)
        if cached is not None and cached[0] == mtime:
            return cached[1]
    doc = load_policy(p)
    with _policy_cache_lock:
        _policy_cache[key] = (mtime, doc)
    return doc


def clear_policy_cache() -> None:
    with _policy_cache_lock:
        _policy_cache.clear()


def _parse_local_datetime(value: Any, tz: ZoneInfo) -> datetime | None:
    """解析 Java LocalDateTime / ISO 字符串 / 数组；naive 时间按政策时区解释。"""
    if value is None:
        return None
    dt: datetime | None = None
    if isinstance(value, datetime):
        dt = value
    elif isinstance(value, str):
        s = value.strip()
        if not s:
            return None
        try:
            dt = datetime.fromisoformat(s.replace("Z", "+00:00"))
        except ValueError:
            return None
    elif isinstance(value, (list, tuple)) and len(value) >= 3:
        try:
            parts = [int(x) for x in value[:6]]
            while len(parts) < 6:
                parts.append(0)
            dt = datetime(*parts)
        except (TypeError, ValueError):
            return None
    elif isinstance(value, (int, float)) and not isinstance(value, bool):
        try:
            dt = datetime.fromtimestamp(value / 1000.0 if value > 1e11 else float(value), tz=tz)
        except (OverflowError, OSError, ValueError):
            return None
    if dt is None:
        return None
    if dt.tzinfo is None:
        return dt.replace(tzinfo=tz)
    return dt.astimezone(tz)


def build_facts(order_data: dict, after_sale_type: str, policy: PolicyDocument,
                now: datetime | None = None) -> dict:
    """把 Java 订单详情 + 请求售后类型组装成规则事实表。

    hours_since_receive 由服务端时间计算（政策时区），客户端无法传入；
    签收时间缺失/不可解析时保留 None，由规则引擎按缺事实处理。
    """
    tz = ZoneInfo(policy.timezone)
    now_dt = now or datetime.now(tz)
    if now_dt.tzinfo is None:
        now_dt = now_dt.replace(tzinfo=tz)
    else:
        now_dt = now_dt.astimezone(tz)

    receive_raw = order_data.get("receiveTime")
    receive_dt = _parse_local_datetime(receive_raw, tz)
    hours_since_receive = None
    if receive_dt is not None:
        hours_since_receive = round((now_dt - receive_dt).total_seconds() / 3600.0, 6)

    return {
        "order": {
            "status": order_data.get("status"),
            "order_type": order_data.get("orderType"),
            "receive_time": receive_raw,
            "after_sale_active": bool(order_data.get("afterSaleActive")),
            "ship_time": order_data.get("shipTime"),
            "created_at": order_data.get("createdAt"),
            "paid_at": order_data.get("paidAt"),
        },
        "hours_since_receive": hours_since_receive,
        "request": {
            "after_sale_type": after_sale_type,
        },
    }


def _resolve_fact(facts: dict, path: str) -> tuple[bool, Any]:
    cur: Any = facts
    for part in path.split("."):
        if not isinstance(cur, dict) or part not in cur:
            return False, None
        cur = cur[part]
    return True, cur


def _eval_leaf(cond: Condition, facts: dict) -> tuple[str, set[str]]:
    found, actual = _resolve_fact(facts, cond.fact or "")
    op = cond.op
    if op in ("is_null", "is_not_null"):
        if not found:
            return UNKNOWN, {cond.fact or ""}
        is_null = actual is None
        ok = is_null if op == "is_null" else not is_null
        return (TRUE if ok else FALSE), set()
    if not found or actual is None:
        return UNKNOWN, {cond.fact or ""}

    target = cond.value
    try:
        if op == "eq":
            ok = actual == target
        elif op == "ne":
            ok = actual != target
        elif op == "in":
            ok = actual in target
        elif op == "not_in":
            ok = actual not in target
        elif op in ("lte", "lt", "gte", "gt"):
            if isinstance(actual, bool) or isinstance(target, bool):
                return FALSE, set()
            if not isinstance(actual, (int, float)):
                return FALSE, set()
            a, b = float(actual), float(target)
            ok = {
                "lte": a <= b,
                "lt": a < b,
                "gte": a >= b,
                "gt": a > b,
            }[op]
        else:  # pragma: no cover - schema 已限制
            raise PolicyConfigError(f"不支持的条件运算符: {op!r}")
    except TypeError:
        # 类型不可比较（例如字符串和数字）：条件不满足，不让脏数据把整轮打挂
        return FALSE, set()
    return (TRUE if ok else FALSE), set()


def eval_condition(cond: Condition, facts: dict) -> tuple[str, set[str]]:
    """三值逻辑求值；返回 (TRUE/FALSE/UNKNOWN, 缺失事实路径集合)。"""
    if cond.all is not None:
        missing: set[str] = set()
        for child in cond.all:
            state, miss = eval_condition(child, facts)
            if state == FALSE:
                return FALSE, set()
            if state == UNKNOWN:
                missing |= miss
        return (UNKNOWN, missing) if missing else (TRUE, set())
    if cond.any is not None:
        missing = set()
        for child in cond.any:
            state, miss = eval_condition(child, facts)
            if state == TRUE:
                return TRUE, set()
            if state == UNKNOWN:
                missing |= miss
        return (UNKNOWN, missing) if missing else (FALSE, set())
    if cond.not_ is not None:
        state, missing = eval_condition(cond.not_, facts)
        if state == TRUE:
            return FALSE, set()
        if state == FALSE:
            return TRUE, set()
        return UNKNOWN, missing
    return _eval_leaf(cond, facts)


def _result_from_rule(policy: PolicyDocument, rule: Rule, missing: list[str] | None = None) -> dict:
    missing_fields = sorted(missing or [])
    missing_info = describe_missing_facts(missing_fields)
    if missing_fields:
        ask = "、".join(missing_info) or "其他订单信息"
        return {
            "policy_id": policy.policy_id,
            "policy_version": policy.policy_version,
            "decision": "need_info",
            "reason_code": "MISSING_FACTS",
            "message": "信息不足，暂时无法判断是否符合售后条件；请补充：" + ask + "。",
            "citation": rule.citation,
            "guidance": rule.guidance or "请补充上述信息后再试，或联系平台人工客服。",
            "matched_rule_id": None,
            "matched_rule_title": None,
            "pending_rule_id": rule.id,
            "missing_fields": missing_fields,
            "missing_info": missing_info,
        }
    return {
        "policy_id": policy.policy_id,
        "policy_version": policy.policy_version,
        "decision": rule.decision,
        "reason_code": rule.reason_code,
        "message": rule.message,
        "citation": rule.citation,
        "guidance": rule.guidance,
        "matched_rule_id": rule.id,
        "matched_rule_title": rule.title,
        "pending_rule_id": None,
        "missing_fields": [],
        "missing_info": [],
    }


def evaluate_policy(policy: PolicyDocument, facts: dict, now: datetime | None = None) -> dict:
    """执行结构化规则判定（确定性的，不调用 LLM/RAG）。

    返回字段：decision / reason_code / message / citation / guidance /
    matched_rule_id / matched_rule_title / missing_fields / policy_version。
    """
    tz = ZoneInfo(policy.timezone)
    now_dt = now or datetime.now(tz)
    if now_dt.tzinfo is None:
        now_dt = now_dt.replace(tzinfo=tz)
    else:
        now_dt = now_dt.astimezone(tz)
    eff_from = policy.effective_from
    if eff_from.tzinfo is None:
        eff_from = eff_from.replace(tzinfo=tz)
    eff_until = policy.effective_until
    if eff_until is not None and eff_until.tzinfo is None:
        eff_until = eff_until.replace(tzinfo=tz)
    if now_dt < eff_from:
        raise PolicyNotEffectiveError(f"售后政策尚未生效: effective_from={policy.effective_from.isoformat()}")
    if eff_until is not None and now_dt > eff_until:
        raise PolicyNotEffectiveError(f"售后政策已过期: effective_until={policy.effective_until.isoformat()}")

    indexed_rules = [
        (idx, rule) for idx, rule in enumerate(policy.rules) if rule.enabled
    ]
    # priority 高的先匹配；同优先级保持文件顺序
    indexed_rules.sort(key=lambda pair: (-pair[1].priority, pair[0]))

    unknown_rules: list[tuple[Rule, list[str]]] = []
    for _, rule in indexed_rules:
        state, missing = eval_condition(rule.when, facts)
        if state == TRUE:
            return _result_from_rule(policy, rule)
        if state == UNKNOWN:
            unknown_rules.append((rule, sorted(missing)))

    if unknown_rules:
        rule, missing = unknown_rules[0]
        return _result_from_rule(policy, rule, missing=missing)

    d = policy.defaults
    return {
        "policy_id": policy.policy_id,
        "policy_version": policy.policy_version,
        "decision": d.decision,
        "reason_code": d.reason_code,
        "message": d.message,
        "citation": d.citation,
        "guidance": d.guidance,
        "matched_rule_id": None,
        "matched_rule_title": None,
        "pending_rule_id": None,
        "missing_fields": [],
        "missing_info": [],
    }


__all__ = [
    "Condition",
    "DefaultDecision",
    "FACT_LABELS",
    "PolicyConfigError",
    "PolicyDocument",
    "PolicyNotEffectiveError",
    "Rule",
    "build_facts",
    "clear_policy_cache",
    "describe_missing_facts",
    "eval_condition",
    "evaluate_policy",
    "get_policy",
    "load_policy",
    "policy_path",
]
