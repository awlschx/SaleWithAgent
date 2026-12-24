# -*- coding: utf-8 -*-
"""UI 操作交接回答硬校验（确定性，注册表驱动）。

当本轮带 `ui_action`（只打开业务界面，不代表执行写操作）时，回答只能引导用户点击入口并在界面完成最终确认：
- 不得声称已经取消/支付/下单/提交/确认收货/评价/修改地址/领取/收藏/加入购物车等；
- 不得声称“已为您打开/跳转”界面；
- 必须明确引导用户点击/打开入口，并在界面中确认。
每个 action 的禁止完成词由 `ui_action_registry.py` 的 `forbidden_claims` 声明，新增卡片无需改本文件。
"""
from __future__ import annotations

import re

from app.graph1.ui_action_registry import all_specs, get_spec

# 适用于所有卡片的通用“已打开/已执行”声称（各 action 的具体完成词在注册表 forbidden_claims 中）
_COMMON_CLAIM_PATTERNS = (
    re.compile(r"已(?:为您)?(?:打开|跳转)(?:订单|结算|售后|地址|评价|支付|优惠|收藏|购物车|界面|页面)"),
    re.compile(r"已经(?:取消|支付|下单|提交|确认收货|评价|修改地址|领取|收藏|加入购物车)"),
)
_FALLBACK_CLAIM_PATTERNS = (
    re.compile(r"已(?:为您)?(?:取消订单|支付|下单|提交订单|确认收货|提交评价|修改地址|取消售后|提交售后|填写退货物流|提交退货物流)"),
    re.compile(
        r"订单已取消|支付成功|下单成功|已提交订单|评价已提交|已提交评价|地址已修改|已修改地址|"
        r"售后申请已提交|已取消售后|退货物流已提交|已提交退货物流|已确认收货"
    ),
)
_HANDOFF_HINT_RE = re.compile(r"点击|打开|入口|界面|页面|操作卡片|卡片|确认")
_PENDING_CONFIRM_RE = re.compile(r"确认|由您|请您|您.*(?:点击|提交|操作)|最终以.*为准")
_ACTION_IDS = "|".join(sorted((re.escape(s.action) for s in all_specs()), key=len, reverse=True))
_ACTION_LEAK_RE = re.compile(
    r"ui_action|\"action\"|\"params\"|requires_user_confirm|" + (r"(?<![A-Za-z0-9_])(?:" + _ACTION_IDS + r")(?![A-Za-z0-9_])" if _ACTION_IDS else r"$^")
)
_FAKE_CARD_RE = re.compile(
    r"(?:请|您可|可以)点击下方.{0,8}(?:操作卡片|按钮|入口)|"
    r"已为您准备.{0,8}(?:操作卡片|入口)|下方操作卡片"
)


def _claims_for(action_id: str) -> list[re.Pattern]:
    spec = get_spec(action_id, include_disabled=True)
    patterns = list(_COMMON_CLAIM_PATTERNS)
    if spec is not None and spec.forbidden_claims:
        for raw in spec.forbidden_claims:
            try:
                patterns.append(re.compile(raw))
            except re.error:
                continue
    else:
        patterns.extend(_FALLBACK_CLAIM_PATTERNS)
    return patterns


def ui_action_answer_problems(answer: str, state: dict) -> list[str]:
    action = state.get("ui_action")
    text = str(answer or "")
    if not action:
        # 没有下发操作卡片时，不能声称“点击操作卡片/下方入口”，否则用户会找不到入口
        if text and _FAKE_CARD_RE.search(text):
            return ["action_card_missing"]
        return []
    problems: list[str] = []
    action_id = str(action.get("action") or "")
    for pattern in _claims_for(action_id):
        match = pattern.search(text)
        if match:
            problems.append(f"completed_claim:{match.group(0)}")
            break
    if _ACTION_LEAK_RE.search(text):
        problems.append("raw_action_leak")
    if not _HANDOFF_HINT_RE.search(text):
        problems.append("missing_handoff_instruction")
    if not _PENDING_CONFIRM_RE.search(text):
        problems.append("missing_user_confirmation_guidance")
    return problems


def _has_definitive_success_claim(text: str, action_id: str) -> bool:
    """在失败/不确定结果下检测确定性成功声称；跳过“是否已…/未能…/未…”这类否定/疑问语境。"""
    if not text:
        return False
    for pattern in _claims_for(action_id):
        for match in pattern.finditer(text):
            start = match.start()
            prefix1 = text[max(0, start - 1):start]
            prefix2 = text[max(0, start - 2):start]
            if prefix1 in ("未", "没", "不", "无") or prefix2 in ("是否", "能否", "没有", "并未", "尚未"):
                continue
            return True
    # 额外的通用成功声称（避免失败结果被说成成功）
    for m in re.finditer(r"成功|已完成|已生效", text):
        start = m.start()
        prefix1 = text[max(0, start - 1):start]
        prefix2 = text[max(0, start - 2):start]
        if prefix1 in ("未", "没", "不", "无") or prefix2 in ("是否", "能否", "没有", "并未", "尚未"):
            continue
        return True
    return False


def write_result_answer_problems(answer: str, state: dict) -> list[str]:
    """Agent 实际写动作的回答硬校验：成功必须依据 write_result；失败/不确定不得声称成功。"""
    wr = state.get("write_result")
    if not isinstance(wr, dict):
        return []
    text = str(answer or "")
    if wr.get("ok") is True and not wr.get("uncertain"):
        return []
    action_id = str(wr.get("action") or "")
    problems: list[str] = []
    if _has_definitive_success_claim(text, action_id):
        problems.append("completed_claim_after_failed_or_uncertain_write")
    if wr.get("uncertain"):
        if not any(w in text for w in ("不确定", "未确认", "确认结果", "刷新", "稍后确认", "无法确定")):
            problems.append("missing_uncertain_guidance")
    else:
        if not any(w in text for w in ("失败", "未完成", "未能", "无法", "未执行", "不存在", "不可", "没有")):
            problems.append("missing_failure_explanation")
    return problems
