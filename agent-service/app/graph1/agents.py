# -*- coding: utf-8 -*-
"""意图路由 Agent 注册表（第一阶段）。

每个 Agent 独立配置：
- 允许的意图 goal、只读工具、UI action（执行器/审批/安全门禁仍复用 graph1）；
- 独立 parser/planner/responder prompt 片段；
- 用于 embedding 召回的典型表达（不是用户聊天内容）。
"""
from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class AgentConfig:
    agent_id: str
    label: str
    user_label: str
    description: str
    goals: frozenset[str]
    allowed_tools: frozenset[str]
    allowed_actions: frozenset[str]
    # 第二阶段：工具参数裁剪（工具名 → 允许的参数名集合）；planner 校验层硬拒绝越权参数
    tool_args: dict[str, frozenset[str]]
    examples: tuple[str, ...]
    parser_addon: str
    planner_addon: str
    responder_addon: str


_Shopping = AgentConfig(
    agent_id="shopping_agent",
    label="导购",
    user_label="商品导购/评价咨询",
    description="商品搜索、推荐、详情、比较、评价与基于已展示商品的追问",
    goals=frozenset({"search", "detail", "review", "compare", "followup"}),
    allowed_tools=frozenset({
        "search_products", "get_product_detail", "get_review_summary", "get_product_reviews",
    }),
    allowed_actions=frozenset({"review_useful", "seckill_join"}),
    tool_args={
        "search_products": frozenset({"query", "category", "price_max", "price_min", "scene"}),
        "get_product_detail": frozenset({"product_id"}),
        "get_review_summary": frozenset({"product_id"}),
        "get_product_reviews": frozenset({"product_id", "page", "size", "rating"}),
    },
    examples=(
        "帮我找一款送妈妈的礼物",
        "推荐一款跑步耳机",
        "这个商品有什么颜色和规格",
        "看看这款商品的评价怎么样",
        "帮我比较这两款哪个更适合",
        "刚才那个还有别的型号吗",
    ),
    parser_addon=(
        "当前路由 Agent：导购 Agent（商品搜索/推荐/详情/比较/评价/追问）。"
        "只处理导购类需求；goal 只能取 search/detail/review/compare/followup；"
        "如果用户明显在问订单、售后、优惠券或账户，clarification.needed=true 并用一句话请用户确认需求。"
    ),
    planner_addon=(
        "只使用商品导购类和评价相关工具；不要查询订单、售后单、优惠券或地址。"
        "用户要买/推荐/比较/看详情或评价时优先完成商品检索与证据收集。"
    ),
    responder_addon="当前由导购 Agent 回答；聚焦商品推荐/详情/评价/比较，不处理订单或售后承诺。",
)

_Order = AgentConfig(
    agent_id="order_agent",
    label="订单",
    user_label="订单查询与订单操作（含取消订单、确认收货等）",
    description="订单列表/详情、发货与物流、订单取消/支付/确认收货/评价/再次购买、下单金额试算",
    goals=frozenset({"order", "preview"}),
    allowed_tools=frozenset({"list_my_orders", "get_order_detail", "preview_order"}),
    allowed_actions=frozenset({
        "order_cancel", "order_pay", "order_receive", "order_review", "order_reorder",
    }),
    tool_args={
        "list_my_orders": frozenset({"status", "page", "size"}),
        "get_order_detail": frozenset({"order_no"}),
        "preview_order": frozenset({"items", "coupon_id"}),
    },
    examples=(
        "查一下我的订单",
        "我的订单什么时候发货",
        "帮我查订单 SG202612210001 的物流",
        "取消订单",
        "确认收货",
        "这单用券后多少钱",
        "帮我试算一下订单金额",
        "再次购买上一单的商品",
    ),
    parser_addon=(
        "当前路由 Agent：订单 Agent（订单查询、订单详情、物流/发货、订单取消/支付/确认收货/评价/再次购买、金额试算）。"
        "goal 只能取 order/preview；订单取消/确认收货等写操作在本 Agent 处理；"
        "明确涉及退款/退货/换货/售后政策/售后进度时归 after_sale，但本 Agent 只处理订单域，遇到售后需求可 clarification.needed=true 请用户确认。"
    ),
    planner_addon=(
        "订单取消/支付/确认收货/评价/再次购买等写操作统一归本 Agent，使用对应 order_* UI 卡片，"
        "不得跳过确认/证据门禁；查询订单优先 list_my_orders，只有消息或 recent_dialogue 明确出现订单号时才 get_order_detail。"
    ),
    responder_addon="当前由订单 Agent 回答；聚焦订单查询和订单相关操作结果，不承诺退款/售后结果。",
)

_AfterSale = AgentConfig(
    agent_id="after_sale_agent",
    label="售后",
    user_label="退款/退货/换货/售后办理",
    description="售后政策咨询、退款/退货/换货资格预检、售后单进度与售后操作",
    goals=frozenset({"after_sale"}),
    allowed_tools=frozenset({
        "search_after_sale_policy", "precheck_after_sale", "list_my_after_sales",
        "get_after_sale_detail", "list_my_orders", "get_order_detail",
    }),
    allowed_actions=frozenset({"after_sale_apply", "after_sale_cancel", "after_sale_return"}),
    tool_args={
        "search_after_sale_policy": frozenset({"query"}),
        "precheck_after_sale": frozenset({"order_no", "after_sale_type", "items"}),
        "list_my_after_sales": frozenset({"status", "order_no", "page", "size"}),
        "get_after_sale_detail": frozenset({"ticket_no"}),
        "list_my_orders": frozenset({"status", "page", "size"}),
        "get_order_detail": frozenset({"order_no"}),
    },
    examples=(
        "我的订单能退货吗",
        "我要申请退款",
        "退货退款怎么操作",
        "售后政策是什么",
        "我的售后进度怎么样了",
        "签收多久内可以退货",
        "帮我取消售后申请",
        "填写退货物流",
    ),
    parser_addon=(
        "当前路由 Agent：售后 Agent（售后政策、退款/退货/换货资格预检、售后进度/售后操作）。"
        "goal 只能取 after_sale；不要归为 order 或 other。"
    ),
    planner_addon=(
        "售后域必须使用售后只读工具获取政策/预检/售后单证据；"
        "售后申请/取消/退货物流等写操作使用 after_sale_* UI 卡片并保留现有确认/证据门禁。"
    ),
    responder_addon="当前由售后 Agent 回答；只依据已校验政策/预检/售后单证据，不承诺未发生的退款或审批结果。",
)

_Coupon = AgentConfig(
    agent_id="coupon_agent",
    label="优惠券",
    user_label="优惠券查询与领券",
    description="我的优惠券、可领取优惠券、领券与优惠券使用规则",
    goals=frozenset({"coupon"}),
    allowed_tools=frozenset({"get_my_coupons", "list_available_coupons"}),
    allowed_actions=frozenset({"coupon_claim"}),
    tool_args={
        "get_my_coupons": frozenset({"status"}),
        "list_available_coupons": frozenset(),
    },
    examples=(
        "我有什么优惠券",
        "有什么券可以领",
        "帮我领一张优惠券",
        "哪张券快过期了",
        "优惠券怎么使用",
        "满减券有哪些",
    ),
    parser_addon=(
        "当前路由 Agent：优惠券 Agent（我的优惠券/可领取优惠券/领券/券规则）。"
        "goal 只能取 coupon；如果用户问的是“用券后这单多少钱”属于订单试算 preview，当前 Agent 可 clarification.needed=true 请用户确认。"
    ),
    planner_addon=(
        "查询用户券用 get_my_coupons，查询可领取券用 list_available_coupons；"
        "领券使用 coupon_claim 卡片并保留现有直写证据门禁。"
    ),
    responder_addon="当前由优惠券 Agent 回答；只引用已校验优惠券证据，不承诺不存在的券。",
)

_Account = AgentConfig(
    agent_id="account_agent",
    label="账户/地址",
    user_label="购物车/收藏/收货地址管理",
    description="购物车、收藏夹、收货地址及结算/地址等账户管理操作（含地址写操作）",
    goals=frozenset({"cart", "favorite", "address", "preview"}),
    allowed_tools=frozenset({
        "get_cart", "list_favorites", "list_addresses", "preview_order",
        "get_my_coupons", "list_available_coupons",
    }),
    allowed_actions=frozenset({
        "cart_checkout", "address_create", "address_edit", "address_delete", "address_set_default",
        "favorite_add", "favorite_remove", "favorite_shop_remove",
        "cart_add", "cart_update_quantity", "cart_set_selected", "cart_select_all",
        "cart_remove", "cart_delete_selected",
    }),
    tool_args={
        "get_cart": frozenset(),
        "list_favorites": frozenset(),
        "list_addresses": frozenset(),
        "preview_order": frozenset({"items", "coupon_id"}),
        "get_my_coupons": frozenset({"status"}),
        "list_available_coupons": frozenset(),
    },
    examples=(
        "我的购物车有什么",
        "修改购物车商品数量",
        "删除选中的购物车商品",
        "我的收藏",
        "取消收藏这个商品",
        "我的收货地址",
        "帮我改一下收货地址",
        "把默认地址改成这个",
        "购物车结算",
    ),
    parser_addon=(
        "当前路由 Agent：账户/地址 Agent（购物车、收藏、收货地址，以及地址相关写操作；也处理购物车结算/金额试算 preview）。"
        "goal 只能取 cart/favorite/address/preview；"
        "地址新增/修改/删除/设为默认等写操作归本 Agent；购物车数量/勾选/删除操作也归本 Agent。"
    ),
    planner_addon=(
        "购物车/收藏/地址查询分别使用 get_cart/list_favorites/list_addresses；"
        "地址和购物车写操作使用对应 address_*/cart_*/favorite_* 卡片；"
        "禁止读取订单列表或售后单，除非用户明确转入其他业务。"
    ),
    responder_addon="当前由账户/地址 Agent 回答；只引用已校验的购物车/收藏/地址证据，写操作结果以真实回执为准。",
)

_General = AgentConfig(
    agent_id="general_agent",
    label="闲聊/其他",
    user_label="闲聊/帮助及其他需求",
    description="问候、闲聊、帮助、反馈与其他非业务查询",
    goals=frozenset({"chitchat", "other"}),
    allowed_tools=frozenset(),
    allowed_actions=frozenset({"help_report", "help_feedback"}),
    tool_args={},
    examples=(
        "你好",
        "你好呀",
        "谢谢你",
        "你是谁",
        "你能做什么",
        "我要反馈问题",
        "我要举报",
        "再见",
    ),
    parser_addon=(
        "当前路由 Agent：闲聊/其他 Agent。"
        "goal 只能取 chitchat/other；不要规划商品/订单/售后工具；需要办理业务时 clarification.needed=true 请用户说明。"
    ),
    planner_addon=(
        "不调用任何业务只读工具；只输出闲聊/帮助类答复。"
        "只有本轮 policy 明确列出用户请求的 UI action 时才允许输出对应帮助中心卡片；"
        "没有明确 action 请求时 ui_action 必须留空，按闲聊回答；"
        "如果用户提出具体业务需求，不要编造数据，交由澄清/后续路由处理。"
    ),
    responder_addon="当前由闲聊/其他 Agent 回答；不编造商品、订单、售后或账户数据。",
)


AGENTS: dict[str, AgentConfig] = {
    cfg.agent_id: cfg
    for cfg in (_Shopping, _Order, _AfterSale, _Coupon, _Account, _General)
}

ALL_AGENTS: tuple[AgentConfig, ...] = tuple(AGENTS.values())

AGENT_IDS: frozenset[str] = frozenset(AGENTS)

# 每个 goal 至少有一个归属 Agent；多个 Agent 共享 preview（订单试算/购物车结算）
GOAL_TO_AGENTS: dict[str, tuple[str, ...]] = {}
for _cfg in ALL_AGENTS:
    for _goal in _cfg.goals:
        GOAL_TO_AGENTS.setdefault(_goal, tuple())
        GOAL_TO_AGENTS[_goal] = (*GOAL_TO_AGENTS[_goal], _cfg.agent_id)


def get_agent(agent_id: str | None) -> AgentConfig | None:
    if not agent_id:
        return None
    return AGENTS.get(str(agent_id))


def agent_catalog_text(agent_ids: list[str] | tuple[str, ...] | None = None) -> str:
    """供 L3 分类 prompt 或 clarify 使用的 Agent 目录。"""
    ids = list(agent_ids) if agent_ids else [cfg.agent_id for cfg in ALL_AGENTS]
    lines = []
    for agent_id in ids:
        cfg = AGENTS.get(agent_id)
        if not cfg:
            continue
        lines.append(f"- {cfg.agent_id}（{cfg.user_label}）：{cfg.description}")
    return "\n".join(lines)


def filter_focus_for_agent(agent_id: str | None, focus: dict | None) -> dict | None:
    """独立上下文：只把该 Agent 需要的业务焦点视图交给 subgraph。

    - 导购/订单/售后/账户需要商品焦点（检索/试算/售后预检/加购收藏）；
    - 优惠券只保留会话约束，不暴露商品列表；
    - 闲聊不暴露业务焦点；
    - 会话级完整 focus 仍由 dispatcher 通过 context.conversation_focus 交给 finalize 落盘。
    """
    if not isinstance(focus, dict):
        return None if focus is None else focus
    if agent_id == "general_agent":
        return None
    if agent_id == "coupon_agent":
        constraints = focus.get("constraints")
        return {"constraints": dict(constraints)} if isinstance(constraints, dict) and constraints else None
    if agent_id in ("shopping_agent", "order_agent", "after_sale_agent", "account_agent"):
        return dict(focus)
    return dict(focus)


def build_agent_planner_policy(cfg: AgentConfig, *,
                               requested_actions: frozenset[str] | set[str] | None = None) -> str:
    tools = "、".join(sorted(cfg.allowed_tools)) if cfg.allowed_tools else "无"
    actions = "、".join(sorted(cfg.allowed_actions)) if cfg.allowed_actions else "无"
    args_lines = []
    for tool in sorted(cfg.tool_args):
        allowed = "、".join(sorted(cfg.tool_args[tool])) or "无"
        args_lines.append(f"  - {tool}: {allowed}")
    args_text = "\n".join(args_lines) if args_lines else "  无"
    if requested_actions is not None:
        effective = "、".join(sorted(requested_actions)) or "无"
        action_rule = (
            f"- 本轮用户明确请求的 UI action（只有这些可用）：{effective}\n"
            "- 没有明确用户请求的 action 本轮禁止输出；如果本轮没有任何明确 action，"
            "按普通闲聊/咨询正常回答，ui_action 必须留空。"
        )
    else:
        action_rule = f"- 只允许输出的 UI action：{actions}"
    return (
        f"[当前 Agent：{cfg.label}（{cfg.agent_id}）]\n"
        f"- 服务范围：{cfg.description}\n"
        f"- 只允许使用的只读工具：{tools}\n"
        f"- 工具参数白名单（只能传这些参数，多余/未知参数会被 validator 硬拒绝）：\n{args_text}\n"
        f"{action_rule}\n"
        f"- 下方通用 prompt 中未列出的工具/卡片在本 Agent 不可用；禁止规划。\n"
        f"- 本 Agent 说明：{cfg.planner_addon}"
    )
