# -*- coding: utf-8 -*-
"""检索阶梯降级（清单 N2）。

零命中不是"库里没有货"，而是某一级条件太紧。本模块只定义「放宽什么、按什么顺序放宽」，
真正的 Milvus/HTTP 调用仍在 app/tools.py —— 策略与 I/O 隔离，便于单测与评测复用。

阶梯（cumulative：每级在前一级基础上只多放宽一项）：
    L0 baseline          category + 价格 + 阈值 0.30 + limit 50
    L1 drop_category     去掉 category（模型推断的软约束，最容易错）
    L2 lower_threshold   阈值 0.30 → 0.20（放宽"语义邻接但不是答案"的边界）
    L3 expand_limit      limit 50 → 200（找回被截断的候选，兜底档）

三条不变量：
    1. **价格永不放宽**。预算/价格带是用户明确说的硬约束，放宽等于骗人；
       阶梯只放宽"可能猜错的推断"和"分数边界"。
    2. **每级只多放宽一项**。触发率才能归因，不会一步梭哈到全库。
    3. **每级必须打标**。结果文本带降级提示，日志/评测按 level 统计触发率。

顺序为什么是 category 先：category 是模型从 query 推断出来的，错映射是零命中的头号原因
（清单 Step C2 第 5 条：目录缺品类时最邻近无关商品填坑）；阈值是连续的分数边界，放宽它
会直接影响结果质量；扩 limit 只是检索器的兜底参数，预期触发率极低。
"""
from __future__ import annotations

from dataclasses import dataclass

from app.logging import log

# ---- L0 基线（改这里等于改线上默认行为，N4 待评测后再动） ----
SIM_THRESHOLD = 0.30
SEARCH_LIMIT = 50
KEEP = 20

# ---- 降级幅度：一次只动一档，别和基线混在一起 ----
SIM_THRESHOLD_FLOOR = 0.20
SEARCH_LIMIT_MAX = 200

# 单次工具调用内阶梯的总预算。超了就停在已执行的档位（宁可少查，不拖垮整轮延迟）
LADDER_BUDGET_S = 4.0

LEVEL_NAMES = {0: "baseline", 1: "drop_category", 2: "lower_threshold", 3: "expand_limit"}


@dataclass(frozen=True)
class Attempt:
    """一档检索条件。filt 为 Milvus 布尔表达式，空串表示不过滤。"""

    level: int
    filt: str
    threshold: float
    limit: int

    @property
    def name(self) -> str:
        return LEVEL_NAMES[self.level]


def _price_clauses(price_max: float | None, price_min: float | None) -> list[str]:
    clauses = []
    if price_max is not None:
        clauses.append(f"price <= {price_max}")
    if price_min is not None:
        clauses.append(f"price >= {price_min}")
    return clauses


def build_ladder(
    category: str | None = None,
    price_max: float | None = None,
    price_min: float | None = None,
) -> list[Attempt]:
    """按当前槽位生成 3–4 档检索条件，L0 一定是原始条件（不改线上默认行为）。

    没有 category 时跳过 L1（没有软约束可放宽），阶梯退化为 L0 → L2 → L3。
    """
    hard = _price_clauses(price_max, price_min)          # 任何一档都保留
    hard_expr = " and ".join(hard)
    base_expr = " and ".join(hard + ([f'category == "{category}"'] if category else []))

    ladder = [Attempt(0, base_expr, SIM_THRESHOLD, SEARCH_LIMIT)]
    if category:
        ladder.append(Attempt(1, hard_expr, SIM_THRESHOLD, SEARCH_LIMIT))
    ladder.append(Attempt(2, hard_expr, SIM_THRESHOLD_FLOOR, SEARCH_LIMIT))
    ladder.append(Attempt(3, hard_expr, SIM_THRESHOLD_FLOOR, SEARCH_LIMIT_MAX))
    return ladder


def select(hits, threshold: float) -> list[dict]:
    """按相似度阈值截断，最多留 KEEP 条。

    pymilvus 对查询无结果时可能返回 [] 或 [[]]，两种都得当成"零命中"而不是让它抛 IndexError。
    """
    rows = hits[0] if hits else []
    return [h for h in rows if float(h["distance"]) >= threshold][:KEEP]


def degrade_note(attempt: Attempt, had_category: bool, had_price: bool) -> str:
    """降级提示：放进工具结果里，让模型如实说明"我放宽了什么"，而不是把放宽结果当严格命中。"""
    if attempt.level == 0:
        return ""

    relaxed = []
    if had_category:
        relaxed.append("分类")
    if attempt.threshold < SIM_THRESHOLD:
        relaxed.append("相关度门槛")
    if attempt.limit > SEARCH_LIMIT:
        relaxed.append("候选范围")
    if not relaxed:
        return ""

    suffix = "；价格条件未放宽" if had_price else ""
    return (
        f"（提示：严格条件无结果，已放宽{'、'.join(relaxed)}{suffix}。"
        f"结果可能不完全贴合需求，请如实说明）\n"
    )


# ---- 观测：各级触发率（按工具调用次数计） ----
_counts = {level: 0 for level in LEVEL_NAMES}
_total = 0


def record(level: int) -> None:
    """记一次检索的最终档位。只在事件循环里调用，无需加锁；
    多 worker 部署时各进程独立计数，聚合统计要按进程合并（见清单 Step H）。"""
    global _total
    _total += 1
    _counts[level] = _counts.get(level, 0) + 1


def stats_text() -> str:
    if not _total:
        return "search_ladder total=0"
    parts = [f"L{k}={v}({v / _total:.0%})" for k, v in sorted(_counts.items())]
    return f"search_ladder total={_total} " + " ".join(parts)


def fallback_stats() -> dict:
    """给评测/自检直接取的快照。"""
    return {
        "total": _total,
        "by_level": dict(_counts),
        "trigger_rate": (1 - _counts[0] / _total) if _total else 0.0,
        "text": stats_text(),
    }


def reset_stats() -> None:
    """评测每个配置跑之前清零，避免两轮数字串味。"""
    global _total
    _total = 0
    for level in _counts:
        _counts[level] = 0
