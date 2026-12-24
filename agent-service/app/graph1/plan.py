# app/graph1/plan.py 或 node.py
from typing import Literal
from pydantic import BaseModel, Field

from app.graph1.ui_actions import UiActionProposal


ToolName = Literal[
    "search_products",
    "get_product_detail",
    "get_review_summary",
    "get_product_reviews",
    "list_my_orders",
    "get_order_detail",
    "preview_order",
    "get_my_coupons",
    "list_available_coupons",
    "get_cart",
    "list_favorites",
    "list_addresses",
    "search_after_sale_policy",
    "precheck_after_sale",
    "list_my_after_sales",
    "get_after_sale_detail",
]


class PlanStep(BaseModel):
    step_id: str = Field(description="本计划内唯一，如 s1/s2")
    tool: ToolName
    args: dict = Field(default_factory=dict, description="必须符合对应工具参数 schema")
    depends_on: list[str] = Field(default_factory=list, description="空=可并行；依赖其他 step_id")
    purpose: str = ""


class Plan(BaseModel):
    steps: list[PlanStep] = Field(default_factory=list)
    # 写操作不落工具：只下发“打开现有业务界面”的 handoff，最终确认由用户在界面完成
    ui_action: UiActionProposal | None = Field(
        default=None,
        description="可选：仅从 planner 提示中的可用 UI 卡片目录选择 action，并按该条目的参数声明填写 params；"
                    "写操作只能通过卡片打开业务界面，Agent 不执行写操作，最终确认由用户在界面点击。"
                    "没有写操作需求时留空。",
    )