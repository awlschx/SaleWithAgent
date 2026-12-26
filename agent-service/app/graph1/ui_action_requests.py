# -*- coding: utf-8 -*-
"""UI action 用户请求前置校验（根因修复）。

原则：没有明确用户诉求的 action 一律不下发，按普通对话处理。
- planner 的 UI 卡片目录按本轮“明确请求的 action”裁剪；
- planner 即使仍生成了未请求的 action，也会在进入 responder 前确定性丢弃；
- verify_evidence 再次兜底，避免旧 checkpoint / 其他路径绕过。
这不是靠示例覆盖：每个 action 都有显式的请求模式，未知 action 默认拒绝（fail closed）。
"""
from __future__ import annotations

import re
from typing import Any

# action → 用户明确表达该操作的文本模式（当前用户消息；不依赖 planner 自觉）
_REQUEST_PATTERNS: dict[str, tuple[str, ...]] = {
    "cart_checkout": (r"购物车.{0,6}结算", r"结算购物车", r"去结算", r"提交订单", r"确认下单", r"结账"),
    "order_cancel": (r"取消.{0,6}订单", r"订单.{0,6}取消", r"不要.{0,4}订单", r"退掉.{0,6}订单"),
    "order_pay": (r"支付.{0,6}订单", r"订单.{0,6}支付", r"去支付", r"付款"),
    "order_receive": (r"确认收货", r"收货确认"),
    "order_review": (r"(?:评价|晒单|写评价|提交评价|评价一下).{0,10}(?:订单|商品|一下|这个|它)?", r"(?:订单|商品).{0,8}评价"),
    "order_reorder": (r"再次购买", r"再买一次", r"再来一单", r"重新购买", r"回购"),
    "after_sale_apply": (
        r"(?:申请|办理|提交|我要|想要|想).{0,6}(?:售后|仅退款|退款|退货|换货)",
        r"(?:我要|我想|帮我).{0,4}(?:退货|退款|换货)",
    ),
    "after_sale_cancel": (r"取消.{0,4}(?:售后|退款|退货|换货)", r"撤销.{0,4}售后", r"取消售后申请"),
    "after_sale_return": (r"退货物流", r"填写.{0,4}退货物流", r"提交.{0,4}退货物流", r"退货单号", r"寄回"),
    "address_create": (r"新增地址", r"添加地址", r"新建地址", r"填写地址", r"创建.{0,4}地址"),
    "address_edit": (r"修改地址", r"编辑地址", r"改地址", r"变更地址", r"改一下.{0,4}地址"),
    "address_delete": (r"删除地址", r"删掉地址", r"移除地址", r"删除.{0,4}收货地址"),
    "address_set_default": (r"设为默认", r"设置默认", r"默认地址"),
    "coupon_claim": (r"(?:^|[，。；,;]\s*)(?:请)?(?:帮我|给我|替我|我要|我想|我想要)?(?:立即|直接)?领(?:取)?(?:券|[^，。；,;？?]{0,32}(?:券|一张))\s*[吧啊。！!]*$",),
    "favorite_add": (r"(?<!取消)(?<!不)收藏", r"加入收藏"),
    "favorite_remove": (r"取消收藏", r"不收藏", r"删除收藏", r"移出收藏"),
    "favorite_shop_remove": (r"取消收藏.{0,8}店铺", r"取消.{0,4}店铺.{0,4}收藏", r"取消.{0,4}收藏.{0,4}店铺"),
    "cart_add": (r"加入购物车", r"加购", r"放入购物车", r"放到购物车", r"添加到购物车"),
    "cart_update_quantity": (r"(?:修改|改|调整|更新).{0,6}(?:数量|件数)", r"数量.{0,4}(?:改|修改|调整)"),
    "cart_set_selected": (r"勾选", r"取消勾选", r"取消选中", r"选中.{0,4}(?:商品|这个|它)"),
    "cart_select_all": (r"全选", r"取消全选", r"全部选中", r"全部勾选"),
    "cart_remove": (r"(?:删除|移除|移出|删掉).{0,6}(?:购物车|商品)", r"从购物车.{0,4}(?:删除|移除)"),
    "cart_delete_selected": (r"删除.{0,6}(?:选中|已选)", r"移除.{0,6}(?:选中|已选)", r"删除选中的"),
    "review_useful": (r"有用", r"点赞", r"点个?赞"),
    "seckill_join": (r"秒杀", r"抢购", r"限时购"),
    "help_report": (r"举报", r"举报中心"),
    "help_feedback": (r"反馈", r"意见", r"建议", r"吐槽", r"改进"),
}

_TOPIC_ACTIONS: dict[str, str] = {
    "help_feedback": "feedback",
    "help_report": "report",
}

_ACTIONS = {action: tuple(re.compile(p, re.IGNORECASE) for p in pats)
            for action, pats in _REQUEST_PATTERNS.items()}


def action_explicitly_requested(action_id: str | None, *, user_text: str = "",
                                intent: dict | None = None) -> bool:
    """用户是否明确请求了这个 UI action（未知 action 默认拒绝）。"""
    action = str(action_id or "").strip()
    if action not in _ACTIONS:
        return False
    slots = (intent or {}).get("slots") if isinstance(intent, dict) else None
    if action in _TOPIC_ACTIONS and isinstance(slots, dict):
        if str(slots.get("topic") or "").strip().lower() == _TOPIC_ACTIONS[action]:
            return True
    text = str(user_text or "")
    if not text:
        return False
    if action == "coupon_claim" and re.search(r"能否|可否|是否|可以吗|吗|如何|怎么|什么|哪些|哪张|[？?]", text):
        return False
    return any(p.search(text.strip()) for p in _ACTIONS[action])


def requested_ui_actions(allowed_actions, *, user_text: str = "",
                         intent: dict | None = None) -> frozenset[str]:
    """返回当前轮明确请求、且该 Agent 允许的 action 集合。"""
    return frozenset(
        a for a in (allowed_actions or ())
        if action_explicitly_requested(a, user_text=user_text, intent=intent)
    )


def action_request_patterns() -> frozenset[str]:
    """供测试/注册表完整性检查使用。"""
    return frozenset(_REQUEST_PATTERNS)
