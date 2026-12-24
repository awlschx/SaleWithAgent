# -*- coding: utf-8 -*-
"""售后政策规则冲突/覆盖（shadowing）静态分析。

方法：对“高优先级规则 vs 低优先级规则”，从两条规则条件中提取事实与取值边界，构造有限代表域
（字符串取字面量 + 其他哨兵；数值取阈值 ±ε 与区间外点；布尔取 true/false；可空事实加入 null），
枚举代表赋值并调用正式的 `eval_condition` 三值逻辑：
- shadowed：低优先级规则的所有可满足赋值都被高优先级规则 TRUE 覆盖 → 低优先级永远命不中（硬错误）；
- overlap：仅部分可满足赋值被高优先级 TRUE 抢先命中 → 规则顺序耦合（警告，需人工确认是预期的优先级设计）；
- unreachable：规则条件在其事实域内没有任何 TRUE 赋值（条件自相矛盾/永假，硬错误）；
- same_priority_overlap：两条同优先级规则存在同时 TRUE 的赋值，求值依赖稳定排序，风险更高。

这是基于代表域的静态近似（不是全量 SMT 证明），但能稳定捕获售后政策里常见的状态/类型/时效/缺失事实遮蔽；
对“receive_time 与 hours_since_receive”这类跨事实业务相关性不做强约束，会把真实相关的分支保守展开，
因此不会漏报，但可能出现预期内的 warnings，应结合 priority 设计评审。
"""
from __future__ import annotations

import itertools
from dataclasses import dataclass, field
from typing import Any, Iterable

from app.after_sale_rules import (
    FALSE,
    TRUE,
    UNKNOWN,
    Condition,
    PolicyDocument,
    Rule,
    eval_condition,
)

MAX_ASSIGNMENTS_PER_PAIR = 200_000


@dataclass
class FactDomain:
    values: set[Any] = field(default_factory=set)
    numeric: set[float] = field(default_factory=set)
    has_bool: bool = False
    has_null_check: bool = False
    raw_values: list[Any] = field(default_factory=list)


def _iterate_leaves(cond: Condition) -> Iterable[Condition]:
    if cond.all is not None:
        for child in cond.all:
            yield from _iterate_leaves(child)
        return
    if cond.any is not None:
        for child in cond.any:
            yield from _iterate_leaves(child)
        return
    if cond.not_ is not None:
        yield from _iterate_leaves(cond.not_)
        return
    yield cond


def collect_facts(cond: Condition) -> set[str]:
    return {str(leaf.fact) for leaf in _iterate_leaves(cond) if leaf.fact}


def _is_number(v: Any) -> bool:
    return isinstance(v, (int, float)) and not isinstance(v, bool)


def _add_literal(domain: FactDomain, value: Any) -> None:
    if isinstance(value, list):
        for v in value:
            _add_literal(domain, v)
        return
    domain.raw_values.append(value)
    if value is None:
        return
    if isinstance(value, bool):
        domain.has_bool = True
        return
    if _is_number(value):
        domain.numeric.add(float(value))
        return
    try:
        domain.values.add(value)
    except TypeError:
        domain.raw_values.append(repr(value))


def build_fact_domains(policy: PolicyDocument) -> dict[str, FactDomain]:
    """从所有启用规则收集事实域；禁用规则不参与运行时判定，也不参与冲突分析。"""
    domains: dict[str, FactDomain] = {}
    for rule in policy.rules:
        if not rule.enabled:
            continue
        for leaf in _iterate_leaves(rule.when):
            fact = str(leaf.fact)
            domain = domains.setdefault(fact, FactDomain())
            op = leaf.op.value if hasattr(leaf.op, "value") else str(leaf.op)
            if op in ("is_null", "is_not_null"):
                domain.has_null_check = True
                continue
            if leaf.value is None:
                domain.has_null_check = True
                continue
            if op in ("eq", "ne", "in", "not_in"):
                _add_literal(domain, leaf.value)
            elif op in ("lte", "lt", "gte", "gt"):
                if _is_number(leaf.value):
                    domain.numeric.add(float(leaf.value))
    return domains


def _domain_values(domain: FactDomain) -> list[Any]:
    values: list[Any] = []
    seen: set[Any] = set()

    def add(v: Any):
        try:
            if v in seen:
                return
            seen.add(v)
            values.append(v)
        except TypeError:
            pass

    if domain.has_bool:
        add(True)
        add(False)
    if domain.numeric:
        nums = sorted(domain.numeric)
        for n in nums:
            add(n - 0.001)
            add(n)
            add(n + 0.001)
            add(n + 1.0)
        add(nums[0] - 1.0)
        add(nums[-1] + 1.0)
    for v in sorted(domain.values, key=lambda x: repr(x)):
        add(v)
    # 字符串/其他哨兵：用来覆盖“不等于任何字面量”的分支
    if domain.values or domain.has_bool or domain.numeric or not domain.has_null_check:
        add("__other__")
    if domain.has_null_check:
        add(None)
        add("__non_null__")
    if not values:
        add("__other__")
    return values


def _set_nested(facts: dict, path: str, value: Any) -> None:
    parts = path.split(".")
    cur = facts
    for part in parts[:-1]:
        nxt = cur.get(part)
        if not isinstance(nxt, dict):
            nxt = {}
            cur[part] = nxt
        cur = nxt
    cur[parts[-1]] = value


def _consistent_assignment(assignment: dict[str, Any]) -> bool:
    """跨事实业务一致性约束：build_facts 中 receive_time 为 null 时 hours_since_receive 必为 null。

    这是静态枚举与运行时事实构建之间少数确定性关系；加入后可去掉 AS-302 与时效规则的伪重叠。
    """
    if "order.receive_time" in assignment and "hours_since_receive" in assignment:
        receive_null = assignment["order.receive_time"] is None
        hours_null = assignment["hours_since_receive"] is None
        if receive_null != hours_null:
            return False
    return True


def _evaluate(cond: Condition, assignment: dict[str, Any]) -> str:
    facts: dict = {}
    for path, value in assignment.items():
        _set_nested(facts, path, value)
    state, _ = eval_condition(cond, facts)
    return state


def _json_safe_assignment(assignment: dict[str, Any]) -> dict[str, Any]:
    out = {}
    for k, v in assignment.items():
        if isinstance(v, float) and v.is_integer():
            out[k] = int(v)
        else:
            out[k] = v
    return out


def _pair_analysis(high: Rule, low: Rule,
                   domains: dict[str, FactDomain]) -> tuple[int, int, int, dict[str, Any] | None]:
    """返回 (low_true_count, overlap_count, high_unknown_low_true_count, example_assignment)。"""
    facts = sorted(collect_facts(high.when) | collect_facts(low.when))
    if not facts:
        return 0, 0, 0, None
    value_lists = [_domain_values(domains.get(f, FactDomain())) for f in facts]
    total = 1
    for values in value_lists:
        total *= len(values)
    if total > MAX_ASSIGNMENTS_PER_PAIR:
        # 防御性：极端规则集不完全枚举；保留文件级告警由调用方控制
        raise ValueError(f"规则对 {high.id}/{low.id} 代表赋值空间过大: {total}")
    low_true = overlap = high_unknown_low_true = 0
    example = None
    for combo in itertools.product(*value_lists):
        assignment = dict(zip(facts, combo))
        if not _consistent_assignment(assignment):
            continue
        high_state = _evaluate(high.when, assignment)
        low_state = _evaluate(low.when, assignment)
        if low_state != TRUE:
            continue
        low_true += 1
        if high_state == TRUE:
            overlap += 1
            if example is None:
                example = _json_safe_assignment(assignment)
        elif high_state == UNKNOWN:
            high_unknown_low_true += 1
    return low_true, overlap, high_unknown_low_true, example


def _order_rules(policy: PolicyDocument) -> list[tuple[int, Rule]]:
    """模拟 evaluate_policy 的排序：priority 降序，同优先级保持原文件顺序。"""
    indexed = [(idx, r) for idx, r in enumerate(policy.rules) if r.enabled]
    indexed.sort(key=lambda pair: -pair[1].priority)
    return indexed


def analyze_policy_conflicts(policy: PolicyDocument) -> dict:
    domains = build_fact_domains(policy)
    ordered = _order_rules(policy)
    issues: list[dict] = []

    # 单规则不可满足检查
    for idx, rule in ordered:
        facts = sorted(collect_facts(rule.when))
        if not facts:
            continue
        value_lists = [_domain_values(domains.get(f, FactDomain())) for f in facts]
        total = 1
        for values in value_lists:
            total *= len(values)
        if total > MAX_ASSIGNMENTS_PER_PAIR:
            issues.append({
                "type": "analysis_skipped", "severity": "error",
                "rule_id": rule.id, "message": f"代表赋值空间过大({total})，无法静态分析",
            })
            continue
        satisfiable = False
        for combo in itertools.product(*value_lists):
            assignment = dict(zip(facts, combo))
            if not _consistent_assignment(assignment):
                continue
            if _evaluate(rule.when, assignment) == TRUE:
                satisfiable = True
                break
        if not satisfiable:
            issues.append({
                "type": "unreachable", "severity": "error",
                "rule_id": rule.id,
                "message": f"规则 {rule.id} 在代表事实域内没有可满足赋值，可能永远无法命中",
            })

    # 两两高优先级 vs 低优先级覆盖分析
    for i in range(len(ordered)):
        high_idx, high = ordered[i]
        for j in range(i + 1, len(ordered)):
            low_idx, low = ordered[j]
            try:
                low_true, overlap, high_unknown, example = _pair_analysis(high, low, domains)
            except ValueError as e:
                issues.append({
                    "type": "analysis_skipped", "severity": "error",
                    "rule_id": low.id, "higher_rule_id": high.id, "message": str(e),
                })
                continue
            if low_true == 0:
                # 已由 unreachable 报告；若仅因代表域与跨事实相关性导致不报，避免重复
                continue
            same_priority = high.priority == low.priority
            if same_priority:
                # 同优先级时不是“高优先级遮蔽低优先级”，而是依赖稳定排序的顺序耦合，风险更高
                if overlap > 0:
                    issues.append({
                        "type": "same_priority_overlap", "severity": "error",
                        "rule_id": low.id, "higher_rule_id": high.id,
                        "priority": {"higher": high.priority, "lower": low.priority},
                        "lower_satisfying_assignments": low_true,
                        "overlap_assignments": overlap,
                        "overlap_ratio": round(overlap / low_true, 4),
                        "decision_conflict": str(high.decision) != str(low.decision)
                        or high.reason_code != low.reason_code,
                        "example": example,
                        "message": f"规则 {low.id} 与同优先级 {high.id} 条件重叠"
                                   f"（{overlap}/{low_true} 个可满足场景同时命中），求值依赖文件顺序",
                    })
            elif overlap == low_true:
                issues.append({
                    "type": "shadowed", "severity": "error",
                    "rule_id": low.id, "higher_rule_id": high.id,
                    "priority": {"higher": high.priority, "lower": low.priority},
                    "lower_satisfying_assignments": low_true,
                    "overlap_assignments": overlap,
                    "example": example,
                    "message": f"规则 {low.id}({low.title}) 的所有可满足场景均被更高优先级 "
                               f"{high.id}({high.title}) 抢先命中，低优先级规则被完全遮蔽",
                })
            elif overlap > 0:
                issues.append({
                    "type": "overlap", "severity": "warning",
                    "rule_id": low.id, "higher_rule_id": high.id,
                    "priority": {"higher": high.priority, "lower": low.priority},
                    "lower_satisfying_assignments": low_true,
                    "overlap_assignments": overlap,
                    "overlap_ratio": round(overlap / low_true, 4),
                    "high_unknown_low_true": high_unknown,
                    "decision_conflict": str(high.decision) != str(low.decision)
                    or high.reason_code != low.reason_code,
                    "example": example,
                    "message": f"规则 {low.id} 与更高优先级 {high.id} 存在部分覆盖："
                               f"低优先级可满足场景 {low_true} 个，其中 {overlap} 个先被高优先级命中",
                })

    shadowed = [x for x in issues if x["type"] == "shadowed"]
    unreachable = [x for x in issues if x["type"] == "unreachable"]
    overlaps = [x for x in issues if x["type"] == "overlap"]
    same_priority = [x for x in issues if x["type"] == "same_priority_overlap"]
    skipped = [x for x in issues if x["type"] == "analysis_skipped"]
    return {
        "policy_id": policy.policy_id,
        "policy_version": policy.policy_version,
        "rule_count": len(policy.rules),
        "enabled_rule_count": sum(1 for r in policy.rules if r.enabled),
        "issues": issues,
        "summary": {
            "shadowed": len(shadowed),
            "unreachable": len(unreachable),
            "overlap": len(overlaps),
            "same_priority_overlap": len(same_priority),
            "analysis_skipped": len(skipped),
        },
        "ok": not (shadowed or unreachable or same_priority or skipped),
    }
