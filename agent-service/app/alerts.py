# -*- coding: utf-8 -*-
"""进程内可解释的滚动窗口告警（与 Prometheus Alertmanager 规则互补）。

为什么既有 Prometheus 规则还做进程内告警：本项目本地/开发环境不强制运行 Prometheus + Alertmanager，
进程内告警让“政策索引不可用、RAG 空命中率异常、工具错误率突增、fallback 率突增”在单进程即可观测，
并在日志里只做状态切换输出（避免刷屏）；生产环境可同时抓取 /metrics 由 Alertmanager 负责通知。

环境变量：
- OBS_ALERT_WINDOW_S=300 / OBS_ALERT_BASELINE_S=300 / OBS_ALERT_SCAN_S=30
- OBS_ALERT_MIN_SAMPLES_RAG=20 / OBS_ALERT_MIN_SAMPLES_TOOL=20 / OBS_ALERT_MIN_SAMPLES_TURN=10
- OBS_ALERT_RAG_EMPTY_THRESHOLD=0.3 / OBS_ALERT_TOOL_ERROR_THRESHOLD=0.2
- OBS_ALERT_FALLBACK_THRESHOLD=0.1 / OBS_ALERT_PLANNER_INVALID_THRESHOLD=0.1
- OBS_ALERT_SPIKE_DELTA=0.1（当前窗口率 ≥ 阈值且较上一基线窗口至少上升该幅度；基线样本不足时只看阈值）
"""
from __future__ import annotations

import os
import threading
import time
from collections import defaultdict, deque
from dataclasses import dataclass, field
from datetime import datetime, timezone
from typing import Any

from app.logging import log


def _env_float(name: str, default: float) -> float:
    try:
        return float(os.getenv(name, str(default)))
    except (TypeError, ValueError):
        return default


def _env_int(name: str, default: int) -> int:
    try:
        return int(os.getenv(name, str(default)))
    except (TypeError, ValueError):
        return default


@dataclass
class AlertConfig:
    window_s: float = 300.0
    baseline_s: float = 300.0
    scan_s: float = 30.0
    min_samples_rag: int = 20
    min_samples_tool: int = 20
    min_samples_turn: int = 10
    min_samples_planner: int = 10
    rag_empty_threshold: float = 0.3
    tool_error_threshold: float = 0.2
    fallback_threshold: float = 0.1
    planner_invalid_threshold: float = 0.1
    spike_delta: float = 0.1

    @classmethod
    def from_env(cls) -> "AlertConfig":
        return cls(
            window_s=_env_float("OBS_ALERT_WINDOW_S", 300.0),
            baseline_s=_env_float("OBS_ALERT_BASELINE_S", 300.0),
            scan_s=_env_float("OBS_ALERT_SCAN_S", 30.0),
            min_samples_rag=_env_int("OBS_ALERT_MIN_SAMPLES_RAG", 20),
            min_samples_tool=_env_int("OBS_ALERT_MIN_SAMPLES_TOOL", 20),
            min_samples_turn=_env_int("OBS_ALERT_MIN_SAMPLES_TURN", 10),
            min_samples_planner=_env_int("OBS_ALERT_MIN_SAMPLES_PLANNER", 10),
            rag_empty_threshold=_env_float("OBS_ALERT_RAG_EMPTY_THRESHOLD", 0.3),
            tool_error_threshold=_env_float("OBS_ALERT_TOOL_ERROR_THRESHOLD", 0.2),
            fallback_threshold=_env_float("OBS_ALERT_FALLBACK_THRESHOLD", 0.1),
            planner_invalid_threshold=_env_float("OBS_ALERT_PLANNER_INVALID_THRESHOLD", 0.1),
            spike_delta=_env_float("OBS_ALERT_SPIKE_DELTA", 0.1),
        )


class RollingEventWindow:
    """按事件种类记录时间戳的轻量滑动窗口（线程安全、有界）。"""

    MAX_EVENTS_PER_KIND = 50000

    def __init__(self) -> None:
        self._events: dict[str, deque[float]] = defaultdict(
            lambda: deque(maxlen=self.MAX_EVENTS_PER_KIND)
        )
        self._lock = threading.Lock()

    def record(self, kind: str, *, at: float | None = None) -> None:
        with self._lock:
            self._events[kind].append(time.monotonic() if at is None else float(at))

    def counts(self, kind: str, *, window_s: float, baseline_s: float,
               now: float | None = None) -> tuple[int, int]:
        """返回 (当前窗口事件数, 上一基线窗口事件数)。"""
        now = time.monotonic() if now is None else float(now)
        current_start = now - window_s
        baseline_start = current_start - baseline_s
        with self._lock:
            queue = self._events.get(kind)
            if not queue:
                return 0, 0
            current = 0
            baseline = 0
            for ts in queue:
                if ts >= current_start:
                    current += 1
                elif ts >= baseline_start:
                    baseline += 1
                # 更早的事件不参与统计；下一次写入时由有界 deque 自然淘汰
        return current, baseline

    def reset(self) -> None:
        with self._lock:
            self._events.clear()


_EVENT_WINDOW = RollingEventWindow()


def get_event_window() -> RollingEventWindow:
    return _EVENT_WINDOW


def reset_event_window() -> None:
    _EVENT_WINDOW.reset()


# ---------------------------------------------------------------------------
# 告警指标 Kinds（由 app.observability 写入）
# ---------------------------------------------------------------------------
# rag_ok / rag_empty / rag_error
# tool_ok / tool_error
# planner_ok / planner_invalid
# turn / fallback


def _rate_alert(
    *,
    name: str,
    severity: str,
    message: str,
    window: RollingEventWindow,
    numerator_kinds: tuple[str, ...],
    denominator_kinds: tuple[str, ...],
    threshold: float,
    min_samples: int,
    config: AlertConfig,
    now: float,
    extra: dict[str, Any] | None = None,
) -> dict:
    cur_num = sum(window.counts(k, window_s=config.window_s, baseline_s=config.baseline_s, now=now)[0]
                  for k in numerator_kinds)
    cur_den = sum(window.counts(k, window_s=config.window_s, baseline_s=config.baseline_s, now=now)[0]
                  for k in denominator_kinds)
    base_num = sum(window.counts(k, window_s=config.window_s, baseline_s=config.baseline_s, now=now)[1]
                   for k in numerator_kinds)
    base_den = sum(window.counts(k, window_s=config.window_s, baseline_s=config.baseline_s, now=now)[1]
                   for k in denominator_kinds)
    rate = (cur_num / cur_den) if cur_den else 0.0
    baseline_rate = (base_num / base_den) if base_den else 0.0
    # 突增判定：达到样本量与阈值，且基线样本足够时要求相对上一窗口上升 ≥ spike_delta；
    # 基线样本不足（冷启动/低流量）时仅按阈值触发，避免刚上线永远不告警。
    spike_ok = base_den < min_samples or (rate - baseline_rate) >= config.spike_delta
    active = cur_den >= min_samples and rate >= threshold and spike_ok
    alert = {
        "name": name,
        "severity": severity,
        "active": active,
        "value": round(rate, 4),
        "threshold": threshold,
        "samples": cur_den,
        "numerator": cur_num,
        "baseline_value": round(baseline_rate, 4),
        "baseline_samples": base_den,
        "spike_delta": config.spike_delta,
        "message": message,
    }
    if extra:
        alert.update(extra)
    return alert


def evaluate_alerts(*, config: AlertConfig | None = None,
                    policy_status: dict | None = None,
                    now: float | None = None,
                    window: RollingEventWindow | None = None) -> list[dict]:
    """计算当前告警列表（不写日志、无副作用，便于单测/健康检查）。"""
    config = config or AlertConfig.from_env()
    window = window or get_event_window()
    now = time.monotonic() if now is None else float(now)

    available = None if policy_status is None else bool(policy_status.get("available"))
    policy_alert = {
        "name": "policy_index_unavailable",
        "severity": "critical",
        "active": available is False,
        "value": None if available is None else (1 if available else 0),
        "threshold": 1,
        "samples": 1 if available is not None else 0,
        "message": "当前政策维度的向量索引不可用或版本不匹配，search_after_sale_policy 会 fail closed；"
                   "请检查 policies 集合并执行 python -m app.create_policy_milvus",
    }
    if policy_status:
        policy_alert["policy_version"] = policy_status.get("policy_version")
        policy_alert["reason"] = policy_status.get("reason")
        policy_alert["rows"] = policy_status.get("rows")

    alerts = [
        policy_alert,
        _rate_alert(
            name="rag_empty_rate_high", severity="high",
            message="政策 RAG 空命中率异常升高（当前窗口空命中/全部有效 RAG 查询）",
            window=window, numerator_kinds=("rag_empty",),
            denominator_kinds=("rag_ok", "rag_empty"),
            threshold=config.rag_empty_threshold, min_samples=config.min_samples_rag,
            config=config, now=now,
        ),
        _rate_alert(
            name="tool_error_rate_spike", severity="high",
            message="工具错误率异常升高（当前窗口工具失败/全部工具调用）",
            window=window, numerator_kinds=("tool_error",),
            denominator_kinds=("tool_ok", "tool_error"),
            threshold=config.tool_error_threshold, min_samples=config.min_samples_tool,
            config=config, now=now,
        ),
        _rate_alert(
            name="fallback_rate_spike", severity="high",
            message="Agent fallback 率异常升高（当前窗口 fallback 事件/全部对话轮次）",
            window=window, numerator_kinds=("fallback",),
            denominator_kinds=("turn",),
            threshold=config.fallback_threshold, min_samples=config.min_samples_turn,
            config=config, now=now,
        ),
        _rate_alert(
            name="planner_invalid_rate_spike", severity="medium",
            message="planner 非法计划率异常升高（planner_invalid/全部 planner 尝试）",
            window=window, numerator_kinds=("planner_invalid",),
            denominator_kinds=("planner_ok", "planner_invalid"),
            threshold=config.planner_invalid_threshold, min_samples=config.min_samples_planner,
            config=config, now=now,
        ),
    ]
    return alerts


def build_alert_snapshot(*, config: AlertConfig | None = None,
                         policy_status: dict | None = None,
                         now: float | None = None,
                         window: RollingEventWindow | None = None) -> dict:
    config = config or AlertConfig.from_env()
    alerts = evaluate_alerts(config=config, policy_status=policy_status, now=now, window=window)
    return {
        "checked_at": datetime.now(timezone.utc).isoformat(),
        "policy_index": policy_status,
        "window_seconds": config.window_s,
        "baseline_seconds": config.baseline_s,
        "thresholds": {
            "rag_empty_rate": config.rag_empty_threshold,
            "tool_error_rate": config.tool_error_threshold,
            "fallback_rate": config.fallback_threshold,
            "planner_invalid_rate": config.planner_invalid_threshold,
            "spike_delta": config.spike_delta,
        },
        "alerts": alerts,
        "active_alerts": [a["name"] for a in alerts if a.get("active")],
    }


@dataclass
class AlertMonitor:
    config: AlertConfig | None = None
    window: RollingEventWindow | None = None
    last_active: dict[str, bool] = field(default_factory=dict)
    last_snapshot: dict | None = None
    _lock: threading.Lock = field(default_factory=threading.Lock)

    def evaluate(self, *, policy_status: dict | None = None, now: float | None = None) -> dict:
        config = self.config or AlertConfig.from_env()
        snapshot = build_alert_snapshot(
            config=config, policy_status=policy_status, now=now, window=self.window,
        )
        with self._lock:
            for alert in snapshot["alerts"]:
                name = alert["name"]
                active = bool(alert["active"])
                previous = self.last_active.get(name)
                if active and previous is not True:
                    # 首次评估即 active 也要输出（启动时索引不可用不能静默）
                    log.warning("ALERT ACTIVE name=%s severity=%s value=%s threshold=%s samples=%s message=%s",
                                name, alert.get("severity"), alert.get("value"),
                                alert.get("threshold"), alert.get("samples"), alert.get("message"))
                elif not active and previous is True:
                    log.info("ALERT RESOLVED name=%s value=%s", name, alert.get("value"))
                self.last_active[name] = active
            self.last_snapshot = snapshot
        return snapshot

    def snapshot(self) -> dict | None:
        with self._lock:
            return self.last_snapshot


_MONITOR = AlertMonitor()


def get_alert_monitor() -> AlertMonitor:
    return _MONITOR
