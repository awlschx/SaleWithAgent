from typing import TypedDict

from langgraph.graph import END, START, StateGraph

from app.graph1.node import (
    prepare,
    make_prepare_node,
    make_router_clarify_node,
    make_parser_node,
    make_planner_node,
    make_approval_prompt_node,
    approval_wait,
    action_approval_prompt,
    action_approval_wait,
    write_executor,
    execute,
    verify_evidence,
    make_responder_node,
    verify_answer,
    clarify,
    fallback,
    make_finalize_node,
    route_after_prepare,
    route_after_parser,
    route_after_planner,
    route_after_approval_prompt,
    route_after_approval_wait,
    route_after_action_approval_prompt,
    route_after_action_approval_wait,
    route_after_verify_evidence,
    route_after_responder,
    route_after_verify_answer,
)
from app.graph1.router import make_router_node, route_after_router
from app.graph1.state import State


class GraphContext(TypedDict, total=False):
    focus: dict | None
    conversation_focus: dict | None
    profile: dict | None
    memories: list | None
    route_clarify_question: str | None
    user_id: int
    turn_id: int
    conversation_id: int
    deadline: float


def build_graph(
    *,
    parser_llm,          # 已 with_structured_output(Intent) 的 runnable
    planner_llm,         # 已 with_structured_output(Plan) 的 runnable
    responder_llm,       # 普通 ChatOpenAI（不绑工具）
    focus_store=None,    # async (conversation_id, new_focus) -> bool
    memory_store=None,   # async (conversation_id, user_id, messages, turn_id) -> bool（语义记忆后台写入）
    router=None,         # 三层意图路由器（IntentRouter / 带 async route(text) 的对象）；None=兼容旧单图路径
    fixed_agent=None,    # 独立 Agent 子图：固定当前 Agent，不装配 router 节点
    approval_tools=None, # 需要人工确认的工具集合（只读工具默认空）
    checkpointer=None,   # 生产用 AsyncPostgresSaver；单测用 InMemorySaver；None=不持久化
):
    builder = StateGraph(State, context_schema=GraphContext)

    # 节点
    builder.add_node("prepare", make_prepare_node(fixed_agent) if fixed_agent else prepare)
    builder.add_node("parser", make_parser_node(parser_llm))
    builder.add_node("planner", make_planner_node(planner_llm))
    builder.add_node("approval_prompt", make_approval_prompt_node(approval_tools))
    builder.add_node("approval_wait", approval_wait)
    builder.add_node("action_approval_prompt", action_approval_prompt)
    builder.add_node("action_approval_wait", action_approval_wait)
    builder.add_node("write_executor", write_executor)
    builder.add_node("executor", execute)
    builder.add_node("verify_evidence", verify_evidence)
    builder.add_node("responder", make_responder_node(responder_llm))
    builder.add_node("verify_answer", verify_answer)
    builder.add_node("clarify", clarify)
    builder.add_node("fallback", fallback)
    builder.add_node("finalize", make_finalize_node(focus_store, memory_store))

    # 入口与边
    builder.add_edge(START, "prepare")

    if router is not None:
        # 第一阶段：router 先选 Agent，再进入现有 parser/planner/executor/responder 与安全门禁
        builder.add_node("router", make_router_node(router))
        builder.add_conditional_edges(
            "prepare", route_after_prepare,
            {"parser": "router", "fallback": "fallback"},
        )
        builder.add_conditional_edges(
            "router", route_after_router,
            {"parser": "parser", "clarify": "clarify", "fallback": "fallback"},
        )
    else:
        builder.add_conditional_edges(
            "prepare", route_after_prepare,
            {"parser": "parser", "fallback": "fallback"},
        )
    builder.add_conditional_edges(
        "parser", route_after_parser,
        {"planner": "planner", "clarify": "clarify", "fallback": "fallback"},
    )
    builder.add_conditional_edges(
        "planner", route_after_planner,
        {"approval_prompt": "approval_prompt", "fallback": "fallback"},
    )
    builder.add_conditional_edges(
        "approval_prompt", route_after_approval_prompt,
        {"approval_wait": "approval_wait", "executor": "executor"},
    )
    builder.add_conditional_edges(
        "approval_wait", route_after_approval_wait,
        {"executor": "executor", "finalize": "finalize"},
    )
    builder.add_edge("executor", "verify_evidence")   # executor 的 failure_code 由 verify_evidence→fallback 兜
    builder.add_conditional_edges(
        "verify_evidence", route_after_verify_evidence,
        {"planner": "planner", "clarify": "clarify",
         "responder": "responder", "fallback": "fallback",
         "action_approval_prompt": "action_approval_prompt",
         "write_executor": "write_executor"},
    )
    builder.add_conditional_edges(
        "action_approval_prompt", route_after_action_approval_prompt,
        {"action_approval_wait": "action_approval_wait", "write_executor": "write_executor"},
    )
    builder.add_conditional_edges(
        "action_approval_wait", route_after_action_approval_wait,
        {"write_executor": "write_executor", "finalize": "finalize"},
    )
    builder.add_edge("write_executor", "responder")
    builder.add_conditional_edges(
        "responder", route_after_responder,
        {"verify_answer": "verify_answer", "fallback": "fallback"},
    )
    builder.add_conditional_edges(
        "verify_answer", route_after_verify_answer,
        {"finalize": "finalize", "responder": "responder", "fallback": "fallback"},
    )

    builder.add_edge("clarify", "finalize")
    builder.add_edge("fallback", "finalize")
    builder.add_edge("finalize", END)

    return builder.compile(checkpointer=checkpointer)


def build_clarify_graph(*, focus_store=None, memory_store=None):
    """router clarify 轻量图（不落 Agent 独立线程/不产生 checkpointer 状态）。"""
    builder = StateGraph(State, context_schema=GraphContext)
    builder.add_node("router_clarify", make_router_clarify_node())
    builder.add_node("finalize", make_finalize_node(focus_store, memory_store))
    builder.add_edge(START, "router_clarify")
    builder.add_edge("router_clarify", "finalize")
    builder.add_edge("finalize", END)
    return builder.compile(checkpointer=None)
