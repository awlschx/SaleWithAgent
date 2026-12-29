"""Supervisor 输出是数据而不是可执行代码。DAG 仅允许注册的只读任务和类型化证据绑定。"""
from __future__ import annotations

import re
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field

from app.graph1.agents import AGENTS


MAX_TASKS = 8
MAX_COUPONS = 8
MAX_PARALLEL = 4

# 只拦截明确的操作指令，不把“能退吗/试算/怎么结算”当成写请求。
_WRITE_COMMAND = re.compile(
    r"(?:帮我|替我|给我|我要|直接|立即|请)(?:直接|立即|先|去|把.{1,10})?"
    r"(?:取消订单|确认收货|支付订单|提交订单|申请退款|申请退货|申请售后|"
    r"删除购物车|清空购物车|加入购物车|修改地址|删除地址|领取优惠券|领一张券)"
    r"|(?:并|然后|再|顺便)(?:帮我|直接|立即)?(?:取消订单|确认收货|提交订单|申请退款|清空购物车)"
)

# 归属按领域确定，而不是借用其他 Agent 的重叠权限。
DAG_TOOLS = {
    "get_cart": "account_agent",
    "list_favorites": "account_agent",
    "list_available_coupons": "coupon_agent",
    "get_my_coupons": "coupon_agent",
    "list_my_orders": "order_agent",
    "get_order_detail": "order_agent",
    "preview_order": "order_agent",
    "list_my_after_sales": "after_sale_agent",
    "precheck_after_sale": "after_sale_agent",
    "search_products": "shopping_agent",
}


class EvidenceBinding(BaseModel):
    model_config = ConfigDict(extra="forbid")
    arg: str = Field(description="目标工具参数名")
    source: str = Field(description="提供证据的前驱任务 step_id")
    select: Literal["cart_items", "selected_cart_items", "latest_order_no",
                    "order_no", "usable_coupon_ids"]


class DagTask(BaseModel):
    model_config = ConfigDict(extra="forbid")
    step_id: str
    agent: str
    tool: str
    args: dict = Field(default_factory=dict)
    depends_on: list[str] = Field(default_factory=list)
    bindings: list[EvidenceBinding] = Field(default_factory=list)


# select -> (来源工具, 目标参数, 目标工具, 校验占位符)
BINDINGS = {
    "cart_items": ("get_cart", "items", {"preview_order"}, [{"product_id": 1, "quantity": 1}]),
    "selected_cart_items": ("get_cart", "items", {"preview_order"}, [{"product_id": 1, "quantity": 1}]),
    "latest_order_no": ("list_my_orders", "order_no",
                        {"get_order_detail", "precheck_after_sale", "list_my_after_sales"}, "SG1"),
    "order_no": ("get_order_detail", "order_no",
                 {"precheck_after_sale", "list_my_after_sales"}, "SG1"),
    "usable_coupon_ids": ("get_my_coupons", "coupon_id", {"preview_order"}, None),
}


def validate_dag(raw_tasks, *, user_text="", approval_tools=(), require_cross_domain=True):
    """执行前验证整个 DAG；不允许部分执行非法计划。运行时再验证解析后的参数。"""
    from app.graph1.node import READ_ONLY_TOOLS, SIDE_EFFECT_TOOLS, TOOL_REGISTRY
    tasks = [DagTask.model_validate(t) for t in raw_tasks]
    if not 1 <= len(tasks) <= MAX_TASKS:
        raise ValueError("task_count")
    if _WRITE_COMMAND.search(user_text):
        raise ValueError("write_request_in_read_dag")
    if sum(b.select == "usable_coupon_ids" for t in tasks for b in t.bindings) > 1:
        raise ValueError("coupon_fanout_budget")
    # 现有售后回答硬校验针对单个预检决策，多个不同决策不可合并成一段结论。
    if sum(t.tool == "precheck_after_sale" for t in tasks) > 1:
        raise ValueError("multiple_prechecks_require_separate_turns")
    by_id = {t.step_id: t for t in tasks}
    if len(by_id) != len(tasks):
        raise ValueError("duplicate_task")
    if require_cross_domain and len({t.agent for t in tasks}) < 2:
        raise ValueError("not_cross_domain")
    for t in tasks:
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,32}", t.step_id):
            raise ValueError("task_id")
        if (t.tool not in DAG_TOOLS or DAG_TOOLS[t.tool] != t.agent
                or t.tool not in READ_ONLY_TOOLS or t.tool in SIDE_EFFECT_TOOLS
                or t.tool in approval_tools or t.tool not in AGENTS[t.agent].allowed_tools):
            raise ValueError("tool_permission")
        if (len(set(t.depends_on)) != len(t.depends_on) or t.step_id in t.depends_on
                or any(dep not in by_id for dep in t.depends_on)):
            raise ValueError("dependency")
        args = dict(t.args)
        for b in t.bindings:
            if b.source not in t.depends_on or b.arg in args:
                raise ValueError("binding_dependency_or_duplicate")
            source_tool, arg, targets, placeholder = BINDINGS[b.select]
            if by_id[b.source].tool != source_tool or b.arg != arg or t.tool not in targets:
                raise ValueError("binding_type")
            if b.select == "usable_coupon_ids" and by_id[b.source].args.get("status") != "ok":
                raise ValueError("coupon_source_must_be_usable")
            # 最新订单是查询第一页的第一项，不能从任意分页中猜。
            if b.select == "latest_order_no" and by_id[b.source].args.get("page", 1) != 1:
                raise ValueError("latest_order_requires_first_page")
            if b.select == "latest_order_no" and not re.search(r"最近|最新|最后|上[一1]笔", user_text):
                raise ValueError("latest_order_not_requested")
            args[b.arg] = placeholder
        if not set(args) <= AGENTS[t.agent].tool_args[t.tool]:
            raise ValueError("tool_arg_permission")
        if "order_no" in t.args and t.args["order_no"] is not None:
            order_no = t.args["order_no"]
            if (not isinstance(order_no, str) or not order_no
                    or not re.search(r"(?<![A-Za-z0-9_-])" + re.escape(order_no) +
                                     r"(?![A-Za-z0-9_-])", user_text)):
                raise ValueError("untraceable_order_no")
        if t.tool == "preview_order" and ("items" in t.args or t.args.get("coupon_id") is not None):
            raise ValueError("preview_requires_evidence_bindings")
        if t.tool == "precheck_after_sale" and t.args.get("items") is not None:
            raise ValueError("item_level_precheck_requires_professional_graph")
        TOOL_REGISTRY[t.tool].args_schema.model_validate(args)
    # Kahn 校验所有节点，包括与主链无关的环。
    done = set()
    while len(done) < len(tasks):
        ready = {t.step_id for t in tasks if t.step_id not in done and set(t.depends_on) <= done}
        if not ready:
            raise ValueError("dependency_cycle")
        done |= ready
    return [t.model_dump() for t in tasks]


def supervisor_task_catalog(approval_tools=()):
    from app.graph1.node import TOOL_REGISTRY

    return "\n".join(
        f"- {tool}: {agent}; 参数 {', '.join(sorted(AGENTS[agent].tool_args[tool])) or '无'}；"
        f"{TOOL_REGISTRY[tool].description}"
        for tool, agent in DAG_TOOLS.items()
        if tool not in approval_tools
    )
