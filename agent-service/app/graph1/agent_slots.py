# -*- coding: utf-8 -*-
"""Agent 专属槽位 schema（第二阶段：按 Agent 更细槽位抽取）。

公共 Intent 仍负责 goal/normalized_query/references/clarification/显式长期偏好/会话约束；
slots 只保存该 Agent 业务执行需要的细粒度字段，经 parser 输出后挂在 state.intent["slots"]，
供 planner/planner 校验/工具参数裁剪使用，不改变既有 canonical Intent 契约。
"""
from __future__ import annotations

from typing import Any, Literal

from pydantic import BaseModel, Field, create_model

from app.graph1.intent import Intent


class ShoppingSlots(BaseModel):
    query: str = Field(default="", description="规范化后的商品检索描述")
    category: str | None = Field(default=None, description="商品品类（40 品类之一或 null）")
    price_min: float | None = Field(default=None, description="最低预算/价格，单位元")
    price_max: float | None = Field(default=None, description="最高预算/价格，单位元")
    brand: str | None = Field(default=None, description="品牌")
    scene: str | None = Field(default=None, description="使用场景")
    attributes: list[str] = Field(default_factory=list, description="颜色/尺码/容量/口味等属性")
    recipient: str | None = Field(default=None, description="送礼对象/使用人")
    compare_targets: list[str] = Field(default_factory=list, description="需要比较的商品名称/焦点序号")


class OrderSlots(BaseModel):
    action: Literal["query", "cancel", "pay", "receive", "review", "reorder", "preview"] = Field(
        default="query", description="订单动作；取消/确认收货等写操作使用对应 action")
    order_no: str | None = Field(default=None, description="SG 开头的订单号；没有就 null")
    status_filter: str | None = Field(default=None, description="订单状态筛选，可为空")
    item_refs: list[str] = Field(default_factory=list, description="商品名称/焦点序号引用")
    quantity: int | None = Field(default=None, description="操作数量（如再次购买/预览）")
    coupon_id: str | None = Field(default=None, description="用户明确给出的用户券 id")
    preview_items: list[dict[str, Any]] = Field(default_factory=list, description="试算商品行")


class AfterSaleSlots(BaseModel):
    mode: Literal["policy", "precheck", "progress", "apply", "cancel", "return"] = Field(
        default="policy", description="售后场景：政策/预检/进度/申请/取消/填退货物流")
    order_no: str | None = Field(default=None, description="SG 开头的订单号")
    ticket_no: str | None = Field(default=None, description="AS 开头的售后单号")
    after_sale_type: str | None = Field(default=None, description="REFUND_ONLY/RETURN_REFUND/EXCHANGE")
    items: list[dict[str, Any]] = Field(default_factory=list, description="申请售后的商品/数量")
    reason: str = Field(default="", description="售后原因/用户描述")
    query: str = Field(default="", description="通用政策/售后查询描述")


class CouponSlots(BaseModel):
    scope: Literal["mine", "available", "claim", "rules"] = Field(
        default="mine", description="我的券/可领取券/领券/券规则")
    status: str | None = Field(default=None, description="优惠券状态筛选")
    template_id: str | None = Field(default=None, description="用户指定的券模板 id")
    selected_coupon_id: str | None = Field(default=None, description="用户选中的用户券 id")


class AccountSlots(BaseModel):
    section: Literal["cart", "favorite", "address"] = Field(default="cart", description="账户业务分区")
    product_id: int | None = Field(default=None, description="商品 id（仅焦点/用户给出时）")
    cart_item_id: int | None = Field(default=None, description="购物车行 id（仅用户/焦点给出时）")
    quantity: int | None = Field(default=None, description="数量")
    selected: bool | None = Field(default=None, description="勾选状态")
    address_id: int | None = Field(default=None, description="地址 id（仅用户/焦点给出时）")
    address_fields: dict[str, str] = Field(default_factory=dict, description="新增/修改地址字段")
    set_default: bool | None = Field(default=None, description="是否设为默认地址")
    item_refs: list[str] = Field(default_factory=list, description="商品名称/焦点序号引用")


class GeneralSlots(BaseModel):
    topic: Literal["greeting", "help", "feedback", "report", "other"] = Field(
        default="other", description="闲聊/帮助/反馈/举报/其他")


SLOT_MODELS: dict[str, type[BaseModel]] = {
    "shopping_agent": ShoppingSlots,
    "order_agent": OrderSlots,
    "after_sale_agent": AfterSaleSlots,
    "coupon_agent": CouponSlots,
    "account_agent": AccountSlots,
    "general_agent": GeneralSlots,
}


def build_agent_parse_model(agent_id: str):
    """为指定 Agent 动态生成 parser 结构化输出模型：Intent 公共字段 + slots。"""
    model = SLOT_MODELS.get(agent_id)
    if model is None:
        raise ValueError(f"未知 Agent: {agent_id}")
    return create_model(
        f"{agent_id}_ParseResult",
        __base__=Intent,
        slots=(model, Field(default_factory=model)),
    )


def render_slot_prompt(agent_id: str) -> str:
    """把该 Agent 槽位字段说明注入 parser prompt（只做业务槽位提示，不复制画像抽取规则）。"""
    model = SLOT_MODELS.get(agent_id)
    if model is None:
        return ""
    lines = [f"当前 Agent 业务槽位（slots，{agent_id}）："]
    for name, field in model.model_fields.items():
        desc = field.description or ""
        lines.append(f"- {name}: {desc}")
    lines.append(
        "除公共 Intent 字段外，请把该 Agent 的业务槽位填入 slots；"
        "slots 只用于业务执行，公共 explicit_preferences/会话 constraints 仍按原规则输出。"
    )
    return "\n".join(lines)
