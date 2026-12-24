# -*- coding: utf-8 -*-
"""UI 操作卡片统一注册表（Python 侧唯一事实来源）。

设计边界：
1. 这里只登记“打开现有业务界面的入口”，Agent 不执行任何写操作；最终确认按钮由用户在业务界面点击。
2. 新增/调整卡片优先只改本注册表（卡片文案/参数/只读依赖/前端 handler/回答硬校验词）；
   前端仍需要一个界面适配 handler（打开页面/弹窗），但不需要再改 Agent graph、prompt 或 Java 持久化。
3. 不把未注册的 action、未知参数或任意路由交给 LLM；planner 目录由本表生成，参数按本表白名单校验。
4. 纯页面打开型（收藏店铺管理、秒杀页、举报/反馈）没有只读 evidence，允许 plan.steps=[]；
   其余动作必须带 evidence 门禁，证据不满足时不下发卡片。
"""
from __future__ import annotations

import re
from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field, model_validator

REGISTRY_VERSION = "ui-actions-2026-12-22.2"


class ParamSpec(BaseModel):
    """单个卡片参数的声明式约束（camelCase 参数名；兼容 snake_case 别名）。"""

    model_config = ConfigDict(extra="forbid")

    type: Literal["string", "integer", "boolean", "array"] = "string"
    required: bool = False
    description: str = ""
    pattern: str | None = None
    min_length: int | None = None
    max_length: int | None = None
    minimum: int | None = None
    maximum: int | None = None
    enum: list[Any] | None = None
    enum_aliases: dict[str, str] = Field(default_factory=dict)
    max_items: int | None = None
    item_fields: dict[str, "ParamSpec"] | None = None
    item_type: Literal["string", "integer", "boolean"] | None = None
    item_minimum: int | None = None
    item_maximum: int | None = None
    aliases: list[str] = Field(default_factory=list)
    # False = 由 gate 从 evidence 补全的内部执行参数（如 cartItemId/cartItemIds），不展示给 planner
    planner_visible: bool = True


ExecutionMode = Literal["ui_handoff", "agent_write_direct", "agent_write_confirm"]
RiskLevel = Literal["low", "medium", "high"]


class UiActionSpec(BaseModel):
    model_config = ConfigDict(extra="forbid")

    action: str
    category: str
    title: str
    description: str
    button_text: str
    params: dict[str, ParamSpec] = Field(default_factory=dict)
    evidence_kinds: list[str] = Field(default_factory=list)
    planner_tools: list[str] = Field(default_factory=list)
    planner_hint: str = ""
    gate: str
    frontend_handler: str | None = None
    execution: ExecutionMode = "ui_handoff"
    risk_level: RiskLevel = "medium"
    write_handler: str | None = None
    agent_enabled: bool = True
    disabled_reason: str = ""
    covers: list[str] = Field(default_factory=list)
    forbidden_claims: list[str] = Field(default_factory=list)


ParamSpec.model_rebuild()

# ParamSpec 的常用复用定义（每次实例化复制，避免跨卡片共享可变状态）
def _ident(required: bool = True, desc: str = "") -> ParamSpec:
    return ParamSpec(
        type="string", required=required, description=desc or "必须原样来自用户消息或最近对话",
        pattern=r"[A-Za-z0-9_-]{1,64}", max_length=64,
    )


def _positive_int(required: bool = True, desc: str = "正整数 id") -> ParamSpec:
    return ParamSpec(type="integer", required=required, minimum=1, description=desc)


def _spec(
    action: str,
    category: str,
    title: str,
    description: str,
    button_text: str,
    *,
    params: dict[str, ParamSpec] | None = None,
    evidence_kinds: list[str] | None = None,
    planner_tools: list[str] | None = None,
    planner_hint: str = "",
    gate: str = "",
    frontend_handler: str | None = None,
    execution: ExecutionMode = "ui_handoff",
    risk_level: RiskLevel = "medium",
    write_handler: str | None = None,
    agent_enabled: bool = True,
    disabled_reason: str = "",
    covers: list[str] | None = None,
    forbidden_claims: list[str] | None = None,
) -> UiActionSpec:
    if execution == "ui_handoff":
        handler = frontend_handler or action
        write = None
    else:
        handler = frontend_handler
        write = write_handler or action
    return UiActionSpec(
        action=action,
        category=category,
        title=title,
        description=description,
        button_text=button_text,
        params=params or {},
        evidence_kinds=evidence_kinds or [],
        planner_tools=planner_tools or [],
        planner_hint=planner_hint,
        gate=gate or action,
        frontend_handler=handler,
        execution=execution,
        risk_level=risk_level,
        write_handler=write,
        agent_enabled=agent_enabled,
        disabled_reason=disabled_reason,
        covers=covers or [],
        forbidden_claims=forbidden_claims or [],
    )


def _hidden(ps: ParamSpec | None = None, **kwargs: Any) -> ParamSpec:
    if ps is not None:
        return ps.model_copy(update={"planner_visible": False})
    return ParamSpec(planner_visible=False, **kwargs)


_ORDER_NO_SPEC = {
    "orderNo": _ident(True, "订单号（SG 开头），必须原样来自用户消息/最近对话"),
}
_TICKET_NO_SPEC = {
    "ticketNo": _ident(True, "售后单号（AS 开头），必须原样来自用户消息/最近对话"),
}

_SPECS: list[UiActionSpec] = [
    # ------------------------------------------------------------------ 订单
    _spec(
        "cart_checkout", "order", "结算当前购物车",
        "打开结算页，确认收货地址和优惠券后，由您点击“提交订单”完成下单。",
        "打开结算页",
        execution="ui_handoff", risk_level="high",
        evidence_kinds=["cart"], planner_tools=["get_cart"], gate="cart_checkout",
        planner_hint="只有用户明确要求结算当前购物车时才输出；立即购买/指定商品下单不输出本卡片，回答说明仅支持当前购物车结算。",
        covers=["Checkout.submit -> createOrder（购物车结算）"],
        forbidden_claims=[r"已(?:为您)?(?:下单|提交订单)", r"下单成功", r"订单已提交", r"已提交订单"],
    ),
    _spec(
        "buy_now", "order", "立即购买",
        "打开商品详情，核对规格和数量后，由您点击“立即购买”并完成后续结算。",
        "打开商品详情",
        execution="ui_handoff", risk_level="high",
        params={
            "productId": _positive_int(False, "商品 id"),
            "spec": ParamSpec(type="string", description="规格（可选）", max_length=128),
            "quantity": ParamSpec(type="integer", minimum=1, maximum=99, description="数量（可选）"),
        },
        evidence_kinds=["detail"], planner_tools=["get_product_detail"], gate="buy_now",
        frontend_handler="buy_now",
        agent_enabled=False,
        disabled_reason="用户明确约定：Agent 下单仅允许打开当前购物车结算入口，不开放立即购买卡片（保留登记便于盘点/以后按产品决定开启）",
        covers=["Detail.buy -> Store.co(fromCart=false)"],
        forbidden_claims=[r"已(?:为您)?(?:下单|提交订单)", r"下单成功"],
    ),
    _spec(
        "order_cancel", "order", "取消订单",
        "核对订单信息后由您二次确认，Agent 才会取消订单。",
        "确认执行",
        execution="agent_write_confirm", risk_level="medium",
        params=dict(_ORDER_NO_SPEC),
        evidence_kinds=["order_detail"], planner_tools=["get_order_detail"], gate="order_cancel",
        planner_hint="没有订单号时先 list_my_orders 并追问，不输出本卡片。",
        covers=["OrderPanel.cancel / OrderDetail.cancel -> cancelOrder"],
        forbidden_claims=[r"已(?:为您)?取消订单", r"订单已取消", r"取消成功"],
    ),
    _spec(
        "order_pay", "order", "支付订单",
        "打开订单详情，由您点击“确认支付”完成模拟支付。",
        "打开订单详情",
        execution="ui_handoff", risk_level="high",
        params=dict(_ORDER_NO_SPEC),
        evidence_kinds=["order_detail"], planner_tools=["get_order_detail"], gate="order_pay",
        planner_hint="没有订单号时先 list_my_orders 并追问，不输出本卡片。",
        covers=["OrderPanel.pay / OrderDetail.pay -> payOrder"],
        forbidden_claims=[r"已(?:为您)?支付", r"支付成功", r"已付款"],
    ),
    _spec(
        "order_receive", "order", "确认收货",
        "打开订单详情，由您点击“确认收货”完成最终确认。",
        "打开订单详情",
        execution="ui_handoff", risk_level="high",
        params=dict(_ORDER_NO_SPEC),
        evidence_kinds=["order_detail"], planner_tools=["get_order_detail"], gate="order_receive",
        planner_hint="没有订单号时先 list_my_orders 并追问，不输出本卡片。",
        covers=["OrderPanel.receive / OrderDetail.receive -> receiveOrder"],
        forbidden_claims=[r"已(?:为您)?确认收货", r"已确认收货", r"确认收货成功"],
    ),
    _spec(
        "order_review", "order", "评价商品",
        "打开订单详情，选择商品后由您填写星级和评价内容并提交。",
        "打开订单详情",
        execution="ui_handoff", risk_level="medium",
        params={
            "orderNo": _ident(True, "订单号（SG 开头），必须来自用户消息/最近对话"),
            "productId": _positive_int(False, "要评价的商品 id（可选，来自消息/对话/focus）"),
            "spec": ParamSpec(type="string", description="商品规格（可选）", max_length=128),
        },
        evidence_kinds=["order_detail"], planner_tools=["get_order_detail"], gate="order_review",
        planner_hint="没有订单号时先 list_my_orders 并追问；商品不明确时不传 productId/spec。",
        covers=["OrderPanel.openReview / OrderDetail.openReview / ReviewForm.submit -> createReview"],
        forbidden_claims=[r"已(?:为您)?(?:提交评价|评价)", r"评价已提交", r"评价成功"],
    ),
    _spec(
        "order_reorder", "order", "再次购买",
        "核对订单后由您二次确认，Agent 才把订单商品再次加入购物车。",
        "确认执行",
        execution="agent_write_confirm", risk_level="medium",
        params=dict(_ORDER_NO_SPEC),
        evidence_kinds=["order_detail"], planner_tools=["get_order_detail"], gate="order_reorder",
        planner_hint="仅已完成或已取消订单可再次购买；加购后的结算仍需用户自行操作。",
        covers=["OrderPanel.again / OrderDetail.again -> reorder"],
        forbidden_claims=[r"已(?:为您)?(?:再次购买|加入购物车)", r"再次购买成功"],
    ),

    # ------------------------------------------------------------------ 售后
    _spec(
        "after_sale_apply", "after_sale", "申请售后",
        "打开订单详情和售后申请弹窗，核对售后类型、商品行与数量后，由您点击“提交售后申请”。",
        "打开售后申请",
        execution="ui_handoff", risk_level="medium",
        params={
            "orderNo": _ident(True, "订单号（SG 开头），必须来自用户消息/最近对话"),
            "afterSaleType": ParamSpec(
                type="string", required=False, description="售后类型（可选；缺省时由预检证据补全）",
                enum=["REFUND_ONLY", "RETURN_REFUND"],
                enum_aliases={"仅退款": "REFUND_ONLY", "退款": "REFUND_ONLY",
                              "退货退款": "RETURN_REFUND", "退货": "RETURN_REFUND"},
            ),
            "items": ParamSpec(
                type="array", required=False, description="商品行/数量预选 [{orderItemId?,productId?,spec?,quantity}]",
                max_items=20,
                item_fields={
                    "orderItemId": _positive_int(False, "订单商品行 id（来自消息/对话）"),
                    "productId": _positive_int(False, "商品 id（来自消息/对话）"),
                    "spec": ParamSpec(type="string", description="规格", max_length=128),
                    "quantity": ParamSpec(type="integer", required=True, minimum=1, maximum=999, description="数量"),
                },
            ),
        },
        evidence_kinds=["after_sale_precheck"], planner_tools=["precheck_after_sale"], gate="after_sale_apply",
        planner_hint="只有订单号和售后类型明确、预检为 eligible 时才下发；换货/类型不明确不输出卡片；售后类型不明确时先追问，不输出卡片。",
        covers=["OrderDetail.applyOpen / AfterSaleForm.submit -> applyAfterSale"],
        forbidden_claims=[r"已(?:为您)?(?:提交|申请)售后", r"售后申请已提交", r"已提交售后申请"],
    ),
    _spec(
        "after_sale_cancel", "after_sale", "取消售后申请",
        "核对售后单后由您二次确认，Agent 才取消该售后申请。",
        "确认执行",
        execution="agent_write_confirm", risk_level="medium",
        params=dict(_TICKET_NO_SPEC),
        evidence_kinds=["after_sale_detail"], planner_tools=["get_after_sale_detail"], gate="after_sale_cancel",
        planner_hint="没有售后单号时先 list_my_after_sales 并追问，不输出本卡片。",
        covers=["AfterSalePanel.cancel -> cancelAfterSale"],
        forbidden_claims=[r"已(?:为您)?取消售后", r"售后申请已取消", r"已取消售后"],
    ),
    _spec(
        "after_sale_return", "after_sale", "填写退货物流",
        "核对退货物流信息后由您二次确认，Agent 才提交退货物流。",
        "确认执行",
        execution="agent_write_confirm", risk_level="medium",
        params={
            **_TICKET_NO_SPEC,
            "returnCompany": ParamSpec(type="string", required=True, min_length=2, max_length=64,
                                        description="退货物流公司（用户明确提供）"),
            "returnTrackingNo": ParamSpec(type="string", required=True, min_length=4, max_length=64,
                                           description="退货物流单号（用户明确提供）"),
        },
        evidence_kinds=["after_sale_detail"], planner_tools=["get_after_sale_detail"], gate="after_sale_return",
        planner_hint="仅已同意的退货退款售后单可填写；没有售后单号时先 list_my_after_sales 并追问。",
        covers=["AfterSalePanel.openReturn / submitReturn -> submitAfterSaleReturn"],
        forbidden_claims=[r"已(?:为您)?(?:提交|填写)退货物流", r"退货物流已提交", r"已提交退货物流"],
    ),

    # ------------------------------------------------------------------ 地址
    _spec(
        "address_create", "address", "新增收货地址",
        "打开“收货地址”页面和新增地址表单，由您填写并点击“保存地址”。",
        "打开新增地址",
        execution="ui_handoff", risk_level="medium",
        evidence_kinds=["addresses"], planner_tools=["list_addresses"], gate="address_create",
        covers=["AddressPanel新增收货地址 / AddrForm.submit -> createAddress"],
        forbidden_claims=[r"地址已保存", r"已(?:为您)?保存地址", r"已新增地址"],
    ),
    _spec(
        "address_edit", "address", "修改收货地址",
        "打开“收货地址”管理；选择要修改的地址后由您编辑并保存。",
        "打开地址管理",
        execution="ui_handoff", risk_level="medium",
        params={"addressId": _positive_int(False, "已有地址 id；不确定时不传，打开地址列表")},
        evidence_kinds=["addresses"], planner_tools=["list_addresses"], gate="address_edit",
        planner_hint="只有消息/对话明确出现地址 id 时才传 addressId；否则省略，由用户在地址列表选择。",
        covers=["AddressPanel.editing / AddrForm.submit -> updateAddress"],
        forbidden_claims=[r"地址已(?:修改|更新|保存)", r"已(?:为您)?修改地址", r"已(?:为您)?保存地址"],
    ),
    _spec(
        "address_delete", "address", "删除收货地址",
        "核对要删除的地址后由您二次确认，Agent 才删除该收货地址。",
        "确认执行",
        execution="agent_write_confirm", risk_level="medium",
        params={
            "addressId": _positive_int(False, "地址 id；仅当消息/对话明确出现时传"),
            "addressKeyword": ParamSpec(type="string", required=False, max_length=64,
                                         description="用户提到的收货人/地区/详细地址关键词，用于从地址簿唯一匹配"),
        },
        evidence_kinds=["addresses"], planner_tools=["list_addresses"], gate="address_delete",
        planner_hint="addressId 不明确时可用 addressKeyword 保留用户提到的收货人/地区/地址关键词，由门禁唯一匹配；不得编造 addressId。",
        covers=["AddressPanel.del -> deleteAddress"],
        forbidden_claims=[r"地址已删除", r"已(?:为您)?删除地址", r"已删除地址"],
    ),
    _spec(
        "address_set_default", "address", "设为默认地址",
        "核对要设为默认的地址后由您二次确认，Agent 才将其设为默认地址。",
        "确认执行",
        execution="agent_write_confirm", risk_level="medium",
        params={
            "addressId": _positive_int(False, "地址 id；仅当消息/对话明确出现时传"),
            "addressKeyword": ParamSpec(type="string", required=False, max_length=64,
                                         description="用户提到的收货人/地区/详细地址关键词，用于从地址簿唯一匹配"),
        },
        evidence_kinds=["addresses"], planner_tools=["list_addresses"], gate="address_set_default",
        planner_hint="addressId 不明确时可用 addressKeyword 保留用户提到的收货人/地区/地址关键词，由门禁唯一匹配；已是默认地址时门禁拒绝。",
        covers=["AddressPanel.setDef -> setDefaultAddress"],
        forbidden_claims=[r"默认地址已更新", r"已(?:为您)?设为默认", r"已设为默认地址"],
    ),

    # ------------------------------------------------------------------ 优惠券 / 收藏
    _spec(
        "coupon_claim", "coupon", "领取优惠券",
        "核对目标优惠券后由 Agent 直接领取；已领取/不可领取时说明原因。",
        "直接领取",
        execution="agent_write_direct", risk_level="low",
        params={
            "couponTemplateId": _positive_int(False, "优惠券模板 id；仅当消息/对话明确出现时传"),
            "couponTitle": ParamSpec(type="string", required=False, max_length=100,
                                     description="券名称/关键词（用户只描述券面时使用）"),
        },
        evidence_kinds=["coupon_templates"], planner_tools=["list_available_coupons"], gate="coupon_claim",
        planner_hint="必须 plan list_available_coupons；可额外 plan get_my_coupons 检查已领取。只给券名时填 couponTitle，不编造 couponTemplateId；必须能唯一确定目标券（或可领券仅一张时自动选择），多张无法确定时不要输出 action，先请用户指定。",
        covers=["HomeView/CouponPanel 立即领取 -> claimCoupon"],
        forbidden_claims=[r"领取成功", r"已(?:为您)?领取", r"已领取", r"已放入我的优惠券"],
    ),
    _spec(
        "favorite_add", "favorite", "收藏商品",
        "核对商品后由 Agent 直接收藏该商品。",
        "直接收藏",
        execution="agent_write_direct", risk_level="low",
        params={
            "productId": _positive_int(False, "商品 id；不传时从商品详情证据补全"),
            "productTitle": ParamSpec(type="string", required=False, max_length=100,
                                       description="用户提到的商品名称/关键词，仅用于和商品详情证据匹配"),
        },
        evidence_kinds=["detail", "favorites"], planner_tools=["get_product_detail", "list_favorites"],
        gate="favorite_add",
        planner_hint="必须同时 plan get_product_detail 和 list_favorites；商品已在收藏夹时不输出 action。",
        covers=["Detail.fav / Fav.toggle -> toggleFavorite"],
        forbidden_claims=[r"已(?:为您)?收藏", r"收藏成功", r"已收藏"],
    ),
    _spec(
        "favorite_remove", "favorite", "取消收藏商品",
        "核对商品后由 Agent 直接取消收藏该商品。",
        "直接取消收藏",
        execution="agent_write_direct", risk_level="low",
        params={
            "productId": _positive_int(False, "要取消收藏的商品 id；仅当来自消息/对话/focus 时传"),
            "productTitle": ParamSpec(type="string", required=False, max_length=100,
                                       description="用户提到的商品名称/关键词，用于从收藏列表唯一匹配"),
        },
        evidence_kinds=["favorites"], planner_tools=["list_favorites"], gate="favorite_remove",
        planner_hint="必须 plan list_favorites；必须能从用户消息/对话/focus/收藏证据唯一确定目标商品；无法确定或有多个商品匹配时不要输出 action，先请用户指定商品。",
        covers=["FavoritesView.removeGoods / Detail.fav -> toggleFavorite"],
        forbidden_claims=[r"已取消收藏", r"取消收藏成功", r"已(?:为您)?取消收藏"],
    ),
    _spec(
        "favorite_shop_remove", "favorite", "取消收藏店铺",
        "打开“收藏的店铺”列表，由您选择店铺并点击“取消收藏”。",
        "打开收藏的店铺",
        gate="open_page",
        planner_hint="纯页面打开型，无只读工具，可 steps=[]；不要追问具体店铺，直接输出卡片打开收藏的店铺列表，由用户选择并点击取消收藏。",
        covers=["FavoritesView.removeShop -> toggleFavoriteShop"],
        forbidden_claims=[r"已取消收藏", r"取消收藏成功", r"已(?:为您)?取消收藏"],
    ),

    # ------------------------------------------------------------------ 购物车 / 评价 / 秒杀 / 帮助
    _spec(
        "cart_add", "cart", "加入购物车",
        "核对商品、规格和数量后，由 Agent 直接加入购物车。",
        "直接加入购物车",
        execution="agent_write_direct", risk_level="low",
        params={
            "productId": _positive_int(False, "商品 id；不传时从商品详情证据补全"),
            "productTitle": ParamSpec(type="string", required=False, max_length=100,
                                       description="用户提到的商品名称/关键词，用于和商品详情证据匹配"),
            "spec": ParamSpec(type="string", required=False, max_length=128, description="规格（可选，不传按商品默认规格）"),
            "quantity": ParamSpec(type="integer", required=False, minimum=1, maximum=99, description="数量（默认 1）"),
        },
        evidence_kinds=["detail"], planner_tools=["get_product_detail"], gate="cart_add",
        planner_hint="必须 plan get_product_detail；商品不明确时先追问；有焦点/明确商品时输出 action，quantity 未说明时不传（默认 1）。",
        covers=["Detail.add / Cart.add -> addCartItem"],
        forbidden_claims=[r"已(?:为您)?加入购物车", r"加入购物车成功", r"已加入购物车"],
    ),
    _spec(
        "cart_update_quantity", "cart", "修改购物车商品数量",
        "核对购物车商品和数量后，由 Agent 直接修改数量。",
        "直接修改数量",
        execution="agent_write_direct", risk_level="low",
        params={
            "productId": _positive_int(False, "购物车商品 id；仅当消息/对话/focus 明确时传"),
            "spec": ParamSpec(type="string", required=False, max_length=128, description="购物车商品规格（可选）"),
            "productTitle": ParamSpec(type="string", required=False, max_length=100,
                                       description="用户提到的商品名称/关键词，用于从购物车证据唯一匹配"),
            "quantity": ParamSpec(type="integer", required=True, minimum=1, maximum=99, description="要修改为的数量"),
            "cartItemId": _hidden(_positive_int(False, "购物车行 id，由门禁从 get_cart 证据补全")),
        },
        evidence_kinds=["cart"], planner_tools=["get_cart"], gate="cart_update_quantity",
        planner_hint="必须 plan get_cart；用户要改数量时传 quantity；目标商品可通过 productId/spec/productTitle 指定，门禁从购物车证据唯一匹配，无法唯一匹配时先追问。",
        covers=["CartDrawer.change(quantity) -> updateCartItem"],
        forbidden_claims=[r"已(?:为您)?(?:修改购物车|修改数量)", r"数量已修改"],
    ),
    _spec(
        "cart_set_selected", "cart", "修改购物车商品勾选",
        "核对购物车商品后，由 Agent 直接勾选或取消勾选该商品。",
        "直接修改勾选",
        execution="agent_write_direct", risk_level="low",
        params={
            "productId": _positive_int(False, "购物车商品 id；仅当消息/对话/focus 明确时传"),
            "spec": ParamSpec(type="string", required=False, max_length=128, description="购物车商品规格（可选）"),
            "productTitle": ParamSpec(type="string", required=False, max_length=100,
                                       description="用户提到的商品名称/关键词，用于从购物车证据唯一匹配"),
            "selected": ParamSpec(type="boolean", required=True, description="true=勾选，false=取消勾选"),
            "cartItemId": _hidden(_positive_int(False, "购物车行 id，由门禁从 get_cart 证据补全")),
        },
        evidence_kinds=["cart"], planner_tools=["get_cart"], gate="cart_set_selected",
        planner_hint="必须 plan get_cart；selected 明确为勾选/取消勾选；目标商品通过 productId/spec/productTitle 指定，门禁唯一匹配，无法确定时先追问。",
        covers=["CartDrawer.change(selected) -> updateCartItem"],
        forbidden_claims=[r"已(?:为您)?(?:勾选|取消勾选)", r"已修改勾选"],
    ),
    _spec(
        "cart_select_all", "cart", "购物车全选/取消全选",
        "由 Agent 直接全选或取消全选购物车商品。",
        "直接全选/取消全选",
        execution="agent_write_direct", risk_level="low",
        params={
            "selected": ParamSpec(type="boolean", required=True, description="true=全选，false=取消全选"),
        },
        evidence_kinds=["cart"], planner_tools=["get_cart"], gate="cart_select_all",
        planner_hint="必须 plan get_cart；只有用户明确要求全选/取消全选全部购物车商品时输出。",
        covers=["CartDrawer.allOn -> selectAllCart"],
        forbidden_claims=[r"已(?:为您)?全选", r"已全选", r"已取消全选"],
    ),
    _spec(
        "cart_remove", "cart", "删除购物车商品",
        "核对要删除的购物车商品后由您二次确认，Agent 才删除该商品。",
        "确认执行",
        execution="agent_write_confirm", risk_level="medium",
        params={
            "productId": _positive_int(False, "购物车商品 id；仅当消息/对话/focus 明确时传"),
            "spec": ParamSpec(type="string", required=False, max_length=128, description="购物车商品规格（可选）"),
            "productTitle": ParamSpec(type="string", required=False, max_length=100,
                                       description="用户提到的商品名称/关键词，用于从购物车证据唯一匹配"),
            "cartItemId": _hidden(_positive_int(False, "购物车行 id，由门禁从 get_cart 证据补全")),
        },
        evidence_kinds=["cart"], planner_tools=["get_cart"], gate="cart_remove",
        planner_hint="必须 plan get_cart；必须唯一指定要删除的商品（productId/spec/productTitle），无法唯一匹配时先追问；删除前会弹出确认卡片。",
        covers=["CartDrawer.del -> removeCartItem"],
        forbidden_claims=[r"已(?:为您)?删除购物车", r"商品已删除", r"已从购物车删除"],
    ),
    _spec(
        "cart_delete_selected", "cart", "删除购物车选中商品",
        "核对当前已选中的购物车商品后由您二次确认，Agent 才删除这些商品。",
        "确认执行",
        execution="agent_write_confirm", risk_level="medium",
        params={
            "cartItemIds": _hidden(
                type="array", required=False, item_type="integer", item_minimum=1,
                description="门禁从 get_cart 证据补全的选中购物车行 id 快照",
            ),
        },
        evidence_kinds=["cart"], planner_tools=["get_cart"], gate="cart_delete_selected",
        planner_hint="必须 plan get_cart；用户明确要求删除购物车中已选中的商品时输出（无参数），门禁会取当前已选中商品快照并在确认卡片中列出。",
        covers=["CartDrawer.delSel -> removeSelectedCart"],
        forbidden_claims=[r"已(?:为您)?删除选中", r"选中商品已删除", r"已删除选中商品"],
    ),
    _spec(
        "review_useful", "review", "评价点“有用”",
        "核对目标评价后，由 Agent 直接将该评价标记为有用。",
        "直接标记有用",
        execution="agent_write_direct", risk_level="low",
        params={
            "productId": _positive_int(False, "商品 id；不传时从评价证据补全"),
            "reviewId": _positive_int(False, "评价 id；仅当消息/对话明确出现时传"),
            "reviewIndex": ParamSpec(type="integer", required=False, minimum=1, maximum=50,
                                     description="目标评价在当前评价列表中的序号（从 1 开始，用户说“第几条”时使用）"),
        },
        evidence_kinds=["review_excerpts"], planner_tools=["get_product_reviews"], gate="review_useful",
        planner_hint="必须 plan get_product_reviews；必须能通过 reviewId 或 reviewIndex（或当前评价列表仅一条）唯一确定目标评价；无法确定时不要输出 action，先请用户指明哪条评价。",
        covers=["Detail.useful -> markReviewUseful"],
        forbidden_claims=[r"已(?:为您)?点有用", r"已标记有用", r"点有用成功"],
    ),
    _spec(
        "seckill_join", "seckill", "参与限时秒杀",
        "打开限时秒杀页面，选择活动商品与收货地址后，由您点击“立即抢购”。",
        "打开限时秒杀",
        execution="ui_handoff", risk_level="high",
        gate="open_page",
        planner_hint="纯页面打开型，无秒杀只读工具，可 steps=[]；不得声称已抢购/已提交。",
        covers=["SeckillView.submit -> submitSeckill"],
        forbidden_claims=[r"抢购成功", r"已(?:为您)?抢购", r"已提交抢购", r"已抢购"],
    ),
    _spec(
        "help_report", "help", "提交举报",
        "打开帮助中心的举报表单，由您填写举报内容并点击“提交举报”。",
        "打开举报中心",
        gate="open_page",
        planner_hint="纯页面打开型，无只读工具，可 steps=[]。",
        covers=["HelpCenter.submitReport -> submitReport"],
        forbidden_claims=[r"举报已提交", r"已(?:为您)?提交举报", r"已提交举报"],
    ),
    _spec(
        "help_feedback", "help", "提交反馈",
        "打开帮助中心的意见反馈表单，由您填写反馈内容并点击“提交反馈”。",
        "打开意见反馈",
        gate="open_page",
        planner_hint="纯页面打开型，无只读工具，可 steps=[]。",
        covers=["HelpCenter.submitFeedback -> submitFeedback"],
        forbidden_claims=[r"反馈已提交", r"已(?:为您)?提交反馈", r"已提交反馈"],
    ),
]

# 校验注册表本身：唯一 action / 非空关键字段 / gate/handler 引用存在（gate 在 ui_action_gates 里校验）
_seen: set[str] = set()
for _s in _SPECS:
    if _s.action in _seen:
        raise RuntimeError(f"UI action 注册重复: {_s.action}")
    _seen.add(_s.action)
    if not _s.title or not _s.description or not _s.button_text:
        raise RuntimeError(f"UI action 缺少卡片文案: {_s.action}")
    if not _s.gate:
        raise RuntimeError(f"UI action 缺少 gate: {_s.action}")
    if _s.execution == "ui_handoff" and not _s.frontend_handler:
        raise RuntimeError(f"UI handoff action 缺少 frontend_handler: {_s.action}")
    if _s.execution != "ui_handoff" and not _s.write_handler:
        raise RuntimeError(f"Agent 写 action 缺少 write_handler: {_s.action}")
UI_ACTIONS: dict[str, UiActionSpec] = {s.action: s for s in _SPECS}


def get_spec(action: str, *, include_disabled: bool = False) -> UiActionSpec | None:
    spec = UI_ACTIONS.get(str(action or ""))
    if spec is None:
        return None
    if not include_disabled and not spec.agent_enabled:
        return None
    return spec


def enabled_specs() -> list[UiActionSpec]:
    return [s for s in _SPECS if s.agent_enabled]


def all_specs() -> list[UiActionSpec]:
    return list(_SPECS)


def card_for(spec: UiActionSpec) -> dict[str, str]:
    return {
        "title": spec.title,
        "description": spec.description,
        "buttonText": spec.button_text,
    }


def _snake_to_camel(name: str) -> str:
    if "_" not in name:
        return name
    first, *rest = name.split("_")
    return first + "".join(p[:1].upper() + p[1:] for p in rest if p)


def _canonical_key(fields: dict[str, ParamSpec], key: str) -> str | None:
    if key in fields:
        return key
    for name, ps in fields.items():
        if key in ps.aliases:
            return name
    camel = _snake_to_camel(str(key))
    if camel in fields:
        return camel
    return None


def _normalize_fields(
    fields: dict[str, ParamSpec],
    raw: Any,
    *,
    context: str = "",
    allow_hidden: bool = False,
) -> dict[str, Any]:
    if raw is None:
        return {}
    if not isinstance(raw, dict):
        raise ValueError(f"{context} 参数必须是对象")
    supplied: dict[str, Any] = {}
    for key, value in raw.items():
        canonical = _canonical_key(fields, str(key))
        if canonical is None:
            # 未注册参数不进入产物，避免 LLM 注入任意前端字段
            continue
        if not allow_hidden and not fields[canonical].planner_visible:
            continue
        if value is not None:
            supplied[canonical] = value
    out: dict[str, Any] = {}
    for name, ps in fields.items():
        if not allow_hidden and not ps.planner_visible:
            continue
        if name in supplied:
            value = supplied[name]
            if isinstance(value, str) and not value.strip():
                value = None
            if value is None:
                if ps.required:
                    raise ValueError(f"{context}{name} 不能为空")
                continue
            out[name] = _normalize_value(name, ps, value, context=context)
        elif ps.required:
            raise ValueError(f"{context}缺少必填参数 {name}")
    return out


def _normalize_value(name: str, ps: ParamSpec, value: Any, *, context: str = "") -> Any:
    if ps.type == "string":
        s = str(value).strip()
        if ps.min_length is not None and len(s) < ps.min_length:
            raise ValueError(f"{context}{name} 长度过短")
        if ps.max_length is not None and len(s) > ps.max_length:
            raise ValueError(f"{context}{name} 过长")
        if ps.pattern and not re.fullmatch(ps.pattern, s):
            raise ValueError(f"{context}{name} 格式不合法")
        if ps.enum:
            mapped = ps.enum_aliases.get(s)
            if mapped is None:
                upper_map = {str(e).upper(): e for e in ps.enum}
                mapped = upper_map.get(s.upper())
            if mapped is None:
                raise ValueError(f"{context}{name} 取值不在允许范围内")
            s = str(mapped)
        return s
    if ps.type == "integer":
        if isinstance(value, bool):
            raise ValueError(f"{context}{name} 必须是整数")
        try:
            n = int(value)
        except (TypeError, ValueError):
            raise ValueError(f"{context}{name} 必须是整数")
        if isinstance(value, float) and not value.is_integer():
            raise ValueError(f"{context}{name} 必须是整数")
        if ps.minimum is not None and n < ps.minimum:
            raise ValueError(f"{context}{name} 小于最小值")
        if ps.maximum is not None and n > ps.maximum:
            raise ValueError(f"{context}{name} 超过最大值")
        return n
    if ps.type == "boolean":
        if isinstance(value, bool):
            return value
        if isinstance(value, str):
            if value.strip().lower() in ("true", "1", "yes"):
                return True
            if value.strip().lower() in ("false", "0", "no"):
                return False
        return bool(value)
    if ps.type == "array":
        if not isinstance(value, list):
            raise ValueError(f"{context}{name} 必须是数组")
        if not value:
            if ps.required:
                raise ValueError(f"{context}{name} 不能为空")
            return [] if not ps.item_fields else []
        if ps.max_items is not None and len(value) > ps.max_items:
            raise ValueError(f"{context}{name} 数量过多")
        if ps.item_fields:
            return [_normalize_fields(ps.item_fields, item, context=f"{context}{name}[].") for item in value]
        if ps.item_type:
            items = []
            for item in value:
                if ps.item_type == "integer":
                    if isinstance(item, bool):
                        raise ValueError(f"{context}{name}[] 必须是整数")
                    try:
                        n = int(item)
                    except (TypeError, ValueError):
                        raise ValueError(f"{context}{name}[] 必须是整数")
                    if ps.item_minimum is not None and n < ps.item_minimum:
                        raise ValueError(f"{context}{name}[] 小于最小值")
                    if ps.item_maximum is not None and n > ps.item_maximum:
                        raise ValueError(f"{context}{name}[] 超过最大值")
                    items.append(n)
                elif ps.item_type == "string":
                    items.append(str(item).strip())
                elif ps.item_type == "boolean":
                    items.append(bool(item))
            return items
        return list(value)
    raise ValueError(f"{context}{name} 类型未注册")


def normalize_params(spec: UiActionSpec, raw: Any, *, allow_hidden: bool = False) -> dict[str, Any]:
    params = _normalize_fields(spec.params, raw, context=f"{spec.action}:", allow_hidden=allow_hidden)
    if spec.action == "after_sale_apply" and params.get("items"):
        for idx, item in enumerate(params["items"]):
            if not item.get("orderItemId") and not item.get("productId"):
                raise ValueError(f"after_sale_apply: items[{idx}] 必须提供 orderItemId 或 productId")
    return params


def render_planner_action_catalog(allowed_actions: set[str] | frozenset[str] | None = None) -> str:
    """把启用的卡片渲染成 planner 目录（prompt 不再维护第二份 action 清单）。

    allowed_actions 不为 None 时只渲染当前 Agent 允许的 UI action。
    """
    lines: list[str] = []
    specs = enabled_specs()
    if allowed_actions is not None:
        specs = [s for s in specs if s.action in allowed_actions]
    for spec in specs:
        params_part = "无"
        if spec.params:
            pieces = []
            for name, ps in spec.params.items():
                if not ps.planner_visible:
                    continue
                req = "必填" if ps.required else "可选"
                typ = ps.type
                if ps.type == "array" and ps.item_fields:
                    sub = ",".join(f"{k}{'*' if v.required else '?'}" for k, v in ps.item_fields.items())
                    typ = f"array[{sub}]"
                elif ps.type == "array" and ps.item_type:
                    typ = f"array[{ps.item_type}]"
                pieces.append(f"{name}({req},{typ}:{ps.description})")
            params_part = "; ".join(pieces) or "无"
        tools = ", ".join(spec.planner_tools) if spec.planner_tools else "无（纯页面打开，可 steps=[]）"
        evidence = ", ".join(spec.evidence_kinds) if spec.evidence_kinds else "无"
        execution_label = {
            "ui_handoff": "打开业务界面由用户最终确认",
            "agent_write_direct": "Agent 直接执行（低风险，无二次确认）",
            "agent_write_confirm": "先弹确认卡片，用户确认后 Agent 执行（中风险）",
        }.get(spec.execution, spec.execution)
        lines.append(
            f"- {spec.action}｜{spec.title}｜执行方式：{execution_label}\n"
            f"  说明：{spec.description}\n"
            f"  参数：{params_part}\n"
            f"  先调用只读工具：{tools}\n"
            f"  必须证据：{evidence}"
        )
        if spec.planner_hint:
            lines.append(f"  提示：{spec.planner_hint}")
    return "\n".join(lines)


def render_planner_prompt(allowed_actions: set[str] | frozenset[str] | None = None,
                          allowed_tools: set[str] | frozenset[str] | None = None) -> str:
    """返回 planner system prompt；可按 Agent 的卡片/工具权限裁剪目录与工具清单。"""
    from app.prompts.system import PLANNER_PROMPT

    prompt = PLANNER_PROMPT.replace(
        "__UI_ACTION_CATALOG__", render_planner_action_catalog(allowed_actions))
    if allowed_tools is not None:
        # 裁剪 planner prompt 顶部的工具清单行：仅保留当前 Agent 允许的工具所在行；
        # 完整权限仍由 planner 输出校验强制保证（prompt 只是软约束）。
        tool_line_re = re.compile(r"^- ([a-z][a-z0-9_ /]*):")
        kept = []
        for line in prompt.splitlines():
            m = tool_line_re.match(line)
            if m:
                names = {n.strip() for n in m.group(1).split("/") if n.strip()}
                if names and not (names & set(allowed_tools)):
                    continue
            kept.append(line)
        prompt = "\n".join(kept)
    return prompt


def registry_summary() -> dict[str, Any]:
    return {
        "version": REGISTRY_VERSION,
        "total": len(_SPECS),
        "enabled": len(enabled_specs()),
        "disabled": [s.action for s in _SPECS if not s.agent_enabled],
        "actions": [s.action for s in enabled_specs()],
        "execution": {
            mode: [s.action for s in enabled_specs() if s.execution == mode]
            for mode in ("ui_handoff", "agent_write_direct", "agent_write_confirm")
        },
    }
