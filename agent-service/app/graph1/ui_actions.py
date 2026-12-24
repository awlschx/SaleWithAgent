# -*- coding: utf-8 -*-
"""Agent 写操作 UI 交接门面（兼容旧导入路径）。

真正的卡片目录/参数校验在 `ui_action_registry.py`，确定性证据门禁在 `ui_action_gates.py`；
本模块只保留：
- `UiActionProposal`：planner 的结构化输出 schema（action + params，兼容旧扁平字段）；
- `normalize_ui_action`：按注册表校验/归一并附带卡片元数据；
- `gate_ui_action`：按只读 evidence 调用注册表指定的门禁并返回最终可下发的卡片。
"""
from __future__ import annotations

import uuid
from typing import Any

from pydantic import BaseModel, ConfigDict, Field

from app.graph1.ui_action_gates import GATE_FUNCTIONS
from app.graph1.ui_action_registry import (
    card_for,
    get_spec,
    normalize_params,
    render_planner_action_catalog,
    render_planner_prompt,
    registry_summary,
)


class UiActionProposal(BaseModel):
    """planner 输出的 UI 操作卡片入口（只描述打开界面，不执行写操作）。

    v7 起统一使用 `{"action": "...", "params": {...}}`；
    为兼容旧测试/旧调用，允许额外的扁平字段（如 order_no）并在归一化时并入 params。
    """

    model_config = ConfigDict(extra="allow")

    action: str = Field(
        description="注册表中的 action id（只能从 planner 提示中的卡片目录选择），"
                    "如 cart_checkout/order_cancel/order_pay/order_receive/order_review/"
                    "order_reorder/after_sale_apply/after_sale_cancel/after_sale_return/"
                    "address_create/address_edit/address_delete/address_set_default/"
                    "coupon_claim/favorite_add/favorite_remove/favorite_shop_remove/"
                    "cart_add/cart_manage/review_useful/seckill_join/help_report/help_feedback",
    )
    params: dict[str, Any] = Field(
        default_factory=dict,
        description="卡片只读参数（camelCase）；只能使用 planner 卡片目录中该 action 声明的参数，禁止编造",
    )

    def to_action(self) -> dict:
        return normalize_ui_action(self)


def _raw_action_parts(raw: Any) -> tuple[str, dict[str, Any]]:
    if isinstance(raw, UiActionProposal):
        action = str(raw.action or "").strip()
        params = dict(raw.params or {})
        for key, value in (raw.model_extra or {}).items():
            if key not in ("action", "params", "card", "requires_user_confirm", "type") and value is not None:
                params.setdefault(key, value)
        return action, params
    if isinstance(raw, dict):
        action = raw.get("action") or raw.get("id")
        raw_params = raw.get("params")
        if raw_params is None:
            params: dict[str, Any] = {}
        elif isinstance(raw_params, dict):
            params = dict(raw_params)
        else:
            raise ValueError("ui_action.params 必须是对象")
        for key, value in raw.items():
            if key in ("action", "params", "card", "requires_user_confirm", "type", "id"):
                continue
            if value is not None:
                params.setdefault(key, value)
        return str(action or "").strip(), params
    raise ValueError("ui_action 必须是对象")


def normalize_ui_action(raw: Any) -> dict | None:
    """planner 输出 → 前端可消费 action；None 表示本轮没有操作卡片。"""
    if raw is None:
        return None
    if isinstance(raw, dict) and not raw:
        return None
    action, params = _raw_action_parts(raw)
    if not action:
        raise ValueError("ui_action.action 不能为空")
    spec = get_spec(action, include_disabled=False)
    if spec is None:
        disabled = get_spec(action, include_disabled=True)
        if disabled is not None:
            raise ValueError(f"UI action 未开放给 Agent: {action}（{disabled.disabled_reason}）")
        raise ValueError(f"未注册的 UI action: {action}")
    normalized = normalize_params(spec, params, allow_hidden=False)
    return {
        "action": spec.action,
        "params": normalized,
        "card": card_for(spec),
        "execution": spec.execution,
        "risk_level": spec.risk_level,
        "requires_user_confirm": spec.execution != "agent_write_direct",
        "action_id": uuid.uuid4().hex,
    }


def gate_ui_action(action: dict | None, evidence: list[dict]) -> dict | None:
    """按只读 evidence 门禁 action；不允许时返回 None（不向前端下发操作入口）。"""
    if not action:
        return None
    name = str(action.get("action") or "")
    spec = get_spec(name, include_disabled=False)
    if spec is None:
        from app.logging import log

        log.info("ui_action_gated action=%s allowed=false reason=unregistered_or_disabled", name)
        return None
    gate_fn = GATE_FUNCTIONS.get(spec.gate)
    if gate_fn is None:
        from app.logging import log

        log.error("ui_action_gated action=%s allowed=false reason=missing_gate:%s", name, spec.gate)
        return None
    new_params, reason = gate_fn(dict(action.get("params") or {}), evidence or [])
    if reason or new_params is None:
        from app.logging import log

        log.info("ui_action_gated action=%s allowed=false reason=%s", name, reason)
        return None
    try:
        normalized = normalize_params(spec, new_params, allow_hidden=True)
    except Exception as e:
        from app.logging import log

        log.warning("ui_action_gated action=%s allowed=false reason=gate_params_invalid:%s", name, e)
        return None
    return {
        "action": spec.action,
        "params": normalized,
        "card": card_for(spec),
        "execution": spec.execution,
        "risk_level": spec.risk_level,
        "requires_user_confirm": spec.execution != "agent_write_direct",
        "action_id": str(action.get("action_id") or uuid.uuid4().hex),
    }


__all__ = [
    "UiActionProposal",
    "normalize_ui_action",
    "gate_ui_action",
    "render_planner_action_catalog",
    "render_planner_prompt",
    "registry_summary",
]
