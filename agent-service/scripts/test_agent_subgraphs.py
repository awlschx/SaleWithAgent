# -*- coding: utf-8 -*-
"""第二阶段自检：Agent 独立子图/slots 槽位/独立 checkpoint thread/调度器/clarify 轻量图/stream 接入。"""
import asyncio
import os
import sys
from pathlib import Path
from types import SimpleNamespace

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

from langchain_core.messages import AIMessage, AIMessageChunk, HumanMessage  # noqa: E402
from langgraph.checkpoint.memory import InMemorySaver  # noqa: E402
from langgraph.types import Command  # noqa: E402

from app.graph1.agent_slots import build_agent_parse_model  # noqa: E402
from app.graph1.agents import AGENTS, filter_focus_for_agent  # noqa: E402
from app.graph1.dispatcher import AgentDispatcher, agent_thread_config  # noqa: E402
from app.graph1.graph import build_clarify_graph, build_graph  # noqa: E402
from app.graph1.intent import Intent  # noqa: E402
from app.graph1.node import make_parser_node  # noqa: E402
from app.graph1.plan import Plan  # noqa: E402
from app.graph1.router import RouteDecision, build_clarify_question  # noqa: E402
from app.graph1.ui_action_registry import enabled_specs  # noqa: E402
from app.graph1.ui_actions import UiActionProposal  # noqa: E402
from app.graph1.ui_action_requests import (  # noqa: E402
    action_explicitly_requested, action_request_patterns,
)
from app.graph1.intent import IntentConstraints  # noqa: E402
from app.routes.stream import sse_events  # noqa: E402


class FakeStructured:
    def __init__(self, result):
        self.result = result
        self.calls = []

    async def ainvoke(self, messages):
        self.calls.append(messages)
        return self.result


class FakeResponder:
    async def astream(self, messages):
        self.calls.append(messages)
        yield AIMessageChunk(content="好的")


class FakeFocusStore:
    async def __call__(self, conversation_id, new_focus):
        return True


class FakeRouter:
    def __init__(self, decision):
        self.decision = decision
        self.calls = []

    async def route(self, text):
        self.calls.append(text)
        return self.decision


class FakeGraph:
    def __init__(self, name, snapshot=None):
        self.name = name
        self.snapshot = snapshot
        self.state_calls = []

    async def aget_state(self, config):
        self.state_calls.append(config)
        return self.snapshot


def check_slots_and_public_profile_extraction():
    for agent_id in AGENTS:
        model = build_agent_parse_model(agent_id)
        assert "slots" in model.model_fields, agent_id
        obj = model(goal=AGENTS[agent_id].goals and next(iter(AGENTS[agent_id].goals)),
                    normalized_query="测试")
        assert hasattr(obj, "slots")
    order_model = build_agent_parse_model("order_agent")
    parsed = order_model(
        goal="order", normalized_query="查订单 SG202612210001",
        slots={"action": "query", "order_no": "SG202612210001"},
        explicit_preferences=[{
            "attribute": "name", "attribute_label": "称呼/姓名",
            "value": "张三", "cardinality": "single", "confidence": 0.95,
            "evidence": "记住，我叫张三",
        }],
    )
    llm = FakeStructured(parsed)
    node = make_parser_node(llm)
    out = asyncio.run(node({
        "messages": [HumanMessage(content="查订单 SG202612210001，记住，我叫张三")],
        "agent": "order_agent",
    }))
    assert out["intent"]["slots"]["order_no"] == "SG202612210001", out["intent"]
    assert out["intent"]["explicit_preferences"][0]["value"] == "张三", \
        "公共 profile_extract（explicit_preferences）必须保留"
    prompt = llm.calls[0][0].content
    assert "当前 Agent 业务槽位" in prompt and "order_no" in prompt
    assert "当前路由 Agent：订单 Agent" in prompt
    print("OK 第二阶段槽位：每 Agent 独立 parser schema/slots；公共 explicit_preferences 仍由公共 parser 抽取")


def check_independent_checkpoint_threads():
    saver = InMemorySaver()
    order_graph = build_graph(
        parser_llm=FakeStructured(Intent(goal="order", normalized_query="查订单")),
        planner_llm=FakeStructured(Plan(steps=[])),
        responder_llm=FakeResponder(), focus_store=FakeFocusStore(),
        fixed_agent="order_agent", checkpointer=saver,
    )
    shop_graph = build_graph(
        parser_llm=FakeStructured(Intent(goal="search", normalized_query="找耳机")),
        planner_llm=FakeStructured(Plan(steps=[])),
        responder_llm=FakeResponder(), focus_store=FakeFocusStore(),
        fixed_agent="shopping_agent", checkpointer=saver,
    )
    order_cfg = agent_thread_config(7, "order_agent")
    shop_cfg = agent_thread_config(7, "shopping_agent")
    assert order_cfg["configurable"]["thread_id"] != shop_cfg["configurable"]["thread_id"]
    assert order_cfg["configurable"]["thread_id"].endswith(":agent:order_agent")
    asyncio.run(order_graph.ainvoke(
        {"messages": [HumanMessage(content="查订单")]},
        config=order_cfg,
        context={"turn_id": 1, "conversation_id": 7},
    ))
    order_snap = asyncio.run(order_graph.aget_state(order_cfg))
    shop_snap = asyncio.run(shop_graph.aget_state(shop_cfg))
    assert order_snap.values.get("messages"), "订单 thread 应持久化自己的消息"
    assert order_snap.values.get("agent") == "order_agent"
    assert not (shop_snap.values or {}).get("messages"), "shopping thread 不应被订单 thread 写入"
    asyncio.run(shop_graph.ainvoke(
        {"messages": [HumanMessage(content="找耳机")]},
        config=shop_cfg,
        context={"turn_id": 2, "conversation_id": 7},
    ))
    order_snap2 = asyncio.run(order_graph.aget_state(order_cfg))
    assert len(order_snap2.values.get("messages") or []) == len(order_snap.values.get("messages") or [])
    print("OK 独立子图/独立 checkpoint thread：订单与导购 thread 互不写入，各自固定 agent")


def check_dispatcher_and_focus_isolation():
    focus = {
        "current": {"items": [{"id": 1, "name": "咖啡豆", "price": 88}]},
        "constraints": {"price_max": 300},
        "last_mentioned_id": 1,
    }
    # 独立上下文：券/闲聊看不到商品业务焦点；账户/导购/订单/售后保留所需商品焦点
    assert filter_focus_for_agent("general_agent", focus) is None
    coupon_focus = filter_focus_for_agent("coupon_agent", focus)
    assert "current" not in (coupon_focus or {}) and coupon_focus["constraints"]["price_max"] == 300
    assert filter_focus_for_agent("shopping_agent", focus)["current"]["items"][0]["id"] == 1

    order_graph = FakeGraph("order", snapshot=SimpleNamespace(interrupts=(), values={}))
    shop_graph = FakeGraph("shop", snapshot=SimpleNamespace(interrupts=(), values={}))
    general_graph = FakeGraph("general", snapshot=SimpleNamespace(interrupts=(), values={}))
    clarify_graph = FakeGraph("clarify")
    router = FakeRouter(RouteDecision(
        agent="order_agent", layer="rule", confidence=1.0, candidates=["order_agent"]))
    dispatcher = AgentDispatcher(
        router=router,
        agent_graphs={"order_agent": order_graph, "shopping_agent": shop_graph,
                      "general_agent": general_graph},
        clarify_graph=clarify_graph,
    )
    messages = [("assistant", "旧消息"), ("user", "查订单")]
    plan = asyncio.run(dispatcher.resolve_run(
        messages=messages, user_message="查订单", conversation_id=7, focus=focus, profile=None, memories=[]))
    assert plan.graph is order_graph and plan.agent == "order_agent"
    assert plan.run_config["configurable"]["thread_id"].endswith(":agent:order_agent")
    assert plan.run_input == {"messages": messages}, "新 Agent thread 使用 DB 最近历史初始化"
    assert plan.context["focus"] == focus and plan.context["conversation_focus"] == focus
    assert order_graph.state_calls and shop_graph.state_calls, "每轮先检查各 Agent thread 是否有挂起 HITL"

    # 已有 Agent thread：只追加当前用户消息，避免重复历史
    order_graph.snapshot = SimpleNamespace(interrupts=(), values={"messages": [AIMessage(content="old")]})
    plan2 = asyncio.run(dispatcher.resolve_run(
        messages=messages, user_message="查订单", conversation_id=7, focus=focus))
    assert plan2.run_input == {"messages": [("user", "查订单")]}, plan2.run_input

    # HITL 挂起：不重新路由，直接 resume 对应 Agent 独立 thread
    order_graph.snapshot = SimpleNamespace(interrupts=[object()], values={})
    router.calls.clear()
    plan3 = asyncio.run(dispatcher.resolve_run(
        messages=messages, user_message="确认执行", conversation_id=7, focus=focus))
    assert plan3.agent == "order_agent" and plan3.layer == "pending_interrupt"
    assert isinstance(plan3.run_input, Command)
    assert plan3.run_input.resume == "确认执行"
    assert router.calls == [], "挂起审批时必须直接 resume，不得重新意图路由"

    # L3 no_business：直接进入 general_agent 独立 thread，不受 topK 业务候选限制，也不 clarify
    order_graph.snapshot = SimpleNamespace(interrupts=(), values={})
    general_router = FakeRouter(RouteDecision(
        agent="general_agent", layer="embedding_llm", confidence=0.3,
        candidates=["order_agent", "shopping_agent"], clarify=False,
        reason="用户陈述养狗，无业务请求", route="no_business"))
    general_dispatcher = AgentDispatcher(
        router=general_router,
        agent_graphs={"order_agent": order_graph, "shopping_agent": shop_graph,
                      "general_agent": general_graph},
        clarify_graph=clarify_graph,
    )
    plan_general = asyncio.run(general_dispatcher.resolve_run(
        messages=messages, user_message="我家养有一条拉布拉多犬", conversation_id=7, focus=focus))
    assert plan_general.graph is general_graph and plan_general.agent == "general_agent"
    assert plan_general.context["route_kind"] == "no_business"
    assert plan_general.run_config["configurable"]["thread_id"].endswith(":agent:general_agent")
    assert plan_general.context["focus"] is None, "general_agent 独立上下文不暴露业务焦点"

    # clarify：不进入任何 Agent thread，走轻量 clarify 图
    order_graph.snapshot = SimpleNamespace(interrupts=(), values={})
    clarify_router = FakeRouter(RouteDecision(
        agent=None, layer="embedding_llm", confidence=0.42,
        candidates=["order_agent", "shopping_agent"], clarify=True,
        question=build_clarify_question(["order_agent", "shopping_agent"])))
    clarify_dispatcher = AgentDispatcher(
        router=clarify_router, agent_graphs={"order_agent": order_graph, "shopping_agent": shop_graph},
        clarify_graph=clarify_graph,
    )
    plan4 = asyncio.run(clarify_dispatcher.resolve_run(
        messages=messages, user_message="那个怎么办", conversation_id=7, focus=focus))
    assert plan4.graph is clarify_graph and plan4.agent is None
    assert "您是想办理以下哪一类" in plan4.context["route_clarify_question"]
    assert plan4.run_input == {"messages": messages}

    # clarify 轻量图实际运行：final_status=CLARIFIED，不产生 Agent 状态
    clarify_graph_real = build_clarify_graph(focus_store=FakeFocusStore(), memory_store=None)
    out = asyncio.run(clarify_graph_real.ainvoke(
        {"messages": messages},
        context={
            "focus": focus, "conversation_focus": focus,
            "route_clarify_question": build_clarify_question(["order_agent"]),
            "turn_id": 1, "conversation_id": 7,
        },
    ))
    assert out["final_status"] == "CLARIFIED" and out.get("agent") is None
    assert "订单" in out["messages"][-1].content
    print("OK 调度器：独立 thread 选择/新老 thread 输入/独立 focus 视图/待审批直接 resume/clarify 轻量图")


def check_sse_dispatcher_context():
    captured = []

    class CapturingAgent:
        async def astream(self, run_input, stream_mode=None, context=None, config=None):
            captured.append((run_input, context, config))
            yield "values", {"messages": [AIMessage(content="ok")], "final_status": "SENT", "phase": "done"}

    class FakeDispatcher:
        async def resolve_run(self, **kwargs):
            return SimpleNamespace(
                graph=CapturingAgent(),
                run_input={"messages": [("user", "hi")]},
                run_config=agent_thread_config(7, "order_agent"),
                context={
                    "focus": None,
                    "conversation_focus": {"constraints": {"price_max": 300}},
                    "route_layer": "rule",
                },
                agent="order_agent",
            )

    async def collect():
        return [f async for f in sse_events(
            agent_obj=FakeDispatcher(),
            messages=[("user", "hi")],
            focus={"constraints": {"price_max": 300}},
            redis=None, key="focus:{7}",
            turn_id=1, user_message="hi", conversation_id=7,
            max_seconds=5,
        )]

    frames = asyncio.run(collect())
    assert any("event: done" in f for f in frames), frames
    assert captured and captured[0][1]["conversation_focus"]["constraints"]["price_max"] == 300
    assert captured[0][1]["focus"] is None, "Agent 独立上下文应使用过滤后的 focus"
    print("OK stream 接入：sse_events 识别 dispatcher，独立上下文与 conversation_focus 正确透传")


def check_unrequested_action_dropped_as_chat():
    # 注册表完整性：所有启用 action 都必须声明明确的用户请求模式
    actions = {s.action for s in enabled_specs()}
    assert actions <= action_request_patterns(), actions - action_request_patterns()
    assert action_explicitly_requested("help_feedback", user_text="我家养有一条拉布拉多犬") is False
    assert action_explicitly_requested("help_report", user_text="我家养有一条拉布拉多犬") is False
    assert action_explicitly_requested("help_feedback", user_text="我要反馈问题") is True
    assert action_explicitly_requested("help_report", user_text="我要举报") is True
    assert action_explicitly_requested("unknown_action", user_text="随便") is False

    class TextResponder:
        def __init__(self, text):
            self.text = text
            self.calls = []

        async def astream(self, messages):
            self.calls.append(messages)
            for i in range(0, len(self.text), 5):
                yield AIMessageChunk(content=self.text[i:i + 5])

    # 根因场景：general_agent planner 幻觉 help_feedback，但用户没有明确请求任何 action
    parser = FakeStructured(Intent(
        goal="other", normalized_query="",
        explicit_preferences=[{
            "attribute": "pet", "attribute_label": "宠物", "value": "拉布拉多犬",
            "cardinality": "multi", "confidence": 0.9,
            "evidence": "我家养有一条拉布拉多犬",
        }],
    ))
    planner = FakeStructured(Plan(
        steps=[], ui_action=UiActionProposal(action="help_feedback", params={})))
    responder = TextResponder("好的，记住了，您家养有一只拉布拉多犬。")
    graph = build_graph(
        parser_llm=parser, planner_llm=planner, responder_llm=responder,
        focus_store=FakeFocusStore(), fixed_agent="general_agent",
        checkpointer=InMemorySaver(),
    )
    out = asyncio.run(graph.ainvoke(
        {"messages": [HumanMessage(content="我家养有一条拉布拉多犬")]},
        config=agent_thread_config(7, "general_agent"),
        context={"turn_id": 1, "conversation_id": 7},
    ))
    assert out["final_status"] == "SENT", out
    assert out["ui_action"] is None, "没有明确 action 时必须丢弃卡片，按普通对话回答"
    assert "操作引导信息校验异常" not in out["messages"][-1].content
    prompt = planner.calls[0][0].content
    assert "help_feedback" not in prompt, "未请求的 help_feedback 不应出现在 planner 卡片目录"
    assert "按普通闲聊/咨询正常回答" in prompt

    # 用户明确请求反馈：保留 help_feedback，且回答必须按卡片引导并通过校验
    parser2 = FakeStructured(Intent(goal="other", normalized_query="我要反馈问题"))
    planner2 = FakeStructured(Plan(
        steps=[], ui_action=UiActionProposal(action="help_feedback", params={})))
    responder2 = TextResponder("请点击打开意见反馈页面，由您填写反馈内容后确认提交。")
    graph2 = build_graph(
        parser_llm=parser2, planner_llm=planner2, responder_llm=responder2,
        focus_store=FakeFocusStore(), fixed_agent="general_agent",
        checkpointer=InMemorySaver(),
    )
    out2 = asyncio.run(graph2.ainvoke(
        {"messages": [HumanMessage(content="我要反馈问题")]},
        config=agent_thread_config(8, "general_agent"),
        context={"turn_id": 1, "conversation_id": 8},
    ))
    assert out2["final_status"] == "SENT", out2
    assert out2["ui_action"] and out2["ui_action"]["action"] == "help_feedback"
    print("OK 明确 action 门禁：未请求 action 确定性丢弃按闲聊回答；明确请求反馈才下发卡片")


def main():
    check_slots_and_public_profile_extraction()
    check_independent_checkpoint_threads()
    check_dispatcher_and_focus_isolation()
    check_sse_dispatcher_context()
    check_unrequested_action_dropped_as_chat()
    print("第二阶段 Agent 独立子图/独立上下文自检全部通过")


if __name__ == "__main__":
    main()
