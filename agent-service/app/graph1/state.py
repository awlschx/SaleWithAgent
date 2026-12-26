from typing import Annotated, TypedDict

from langchain_core.messages import AnyMessage
from langgraph.graph.message import add_messages


class State(TypedDict):
    messages:Annotated[list[AnyMessage],add_messages]
    intent:dict|None #parser输出：目标，约束，指代，缺失信息，是否需要澄清
    plan:list[dict]|None #planner输出，步骤/工具名/参数/顺序或并行组
    ui_action:dict|None #planner输出/verify_evidence门禁后的 UI 操作入口/Agent 写动作
    approval:dict|None #HITL：待审批动作/决策记录（status=pending/approved/rejected）；含 action_write 二次确认
    write_result:dict|None #Agent 写执行器输出：动作、成功/失败/不确定、摘要、数据、写后证据
    evidence:list[dict] #executor输出：紧凑证据

    # 三层意图路由结果（阶段一：router 选 Agent，执行/门禁仍复用 graph1）
    agent:str|None #选中的 Agent id（shopping/order/after_sale/coupon/account/general）
    route_layer:str|None #rule / embedding / embedding_llm / router_error
    route_confidence:float|None
    route_candidates:list[str]
    route_clarify_question:str|None
    route_kind:str|None # business / no_business（第二阶段 L3 路由轴）

    phase:str#当前处在什么阶段
    replan_count:int #证据校验失败后的重规划次数
    evidence_violations: list[dict]  # verify_evidence 产物（当前尝试覆盖）
    answer_violations: list[dict]  # verify_answer 产物（当前尝试覆盖）
    answer_retried: bool
    final_status:str
    failure_code:str|None

