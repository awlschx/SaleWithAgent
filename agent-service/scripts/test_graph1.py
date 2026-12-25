# -*- coding: utf-8 -*-
"""graph1 多 Agent 图自检：不联网、不调真实模型与 Java。

    python scripts/test_graph1.py

覆盖：节点导入/建图、正常检索链路、parser/planner 失败兜底、编造回答兜底、
约束不满足重规划一次后兜底、空计划闲聊、focus runtime context 传递、焦点落盘、
以及 SSE 终态协议（实时进度 / 校验后的正文）。
"""
import asyncio
import json
import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

from langchain_core.messages import AIMessage, AIMessageChunk, HumanMessage, ToolMessage  # noqa: E402
from langgraph.checkpoint.memory import InMemorySaver  # noqa: E402
from langgraph.runtime import get_runtime  # noqa: E402
from langgraph.types import Command  # noqa: E402

import app.graph1.node as node_mod  # noqa: E402
from app.graph1.graph import build_graph  # noqa: E402
from app.graph1.intent import Intent, IntentConstraints  # noqa: E402
from app.graph1.plan import Plan, PlanStep  # noqa: E402
from app.graph1.runtime import prepare_run, thread_config  # noqa: E402


class FakeStructuredLLM:
    """模拟 with_structured_output 的 runnable：ainvoke 返回 Pydantic 对象。"""

    def __init__(self, result=None, exc=None):
        self.result = result
        self.exc = exc
        self.calls = []

    async def ainvoke(self, messages):
        self.calls.append(messages)
        if self.exc:
            raise self.exc
        result = self.result
        if callable(result):
            result = result(len(self.calls))
        return result


class FakeResponderLLM:
    def __init__(self, text):
        self.text = text
        self.calls = []

    async def astream(self, messages):
        self.calls.append(messages)
        for i in range(0, len(self.text), 5):
            yield AIMessageChunk(content=self.text[i:i + 5])


class FakeTool:
    def __init__(self, fn):
        self.fn = fn
        self.calls = []

    async def ainvoke(self, args):
        self.calls.append(args)
        out = self.fn(args)
        if isinstance(out, Exception):
            raise out
        return out


class FakeFocusStore:
    def __init__(self):
        self.calls = []

    async def __call__(self, conversation_id, new_focus):
        self.calls.append((conversation_id, new_focus))
        return True


SEARCH_TEXT = "检索方向：蓝牙耳机\n101｜测试蓝牙耳机｜199元｜分类耳机 | 黑色 入耳式"
ANSWER_TEXT = (
    "共找到 1 件相关商品，价格区间 199–199 元：\n"
    "101｜测试蓝牙耳机｜199元\n\n"
    "有预算或场景偏好吗？"
)
CTX = {
    "focus": None,
    "turn_id": 11,
    "conversation_id": 7,
    "deadline": 0.0,
}


def _install_fake_tools(monkeypatch_dict=None, search_out=SEARCH_TEXT, search_exc=None):
    """把执行器依赖的工具替换成 fake；返回 (fake_search, restore)。"""
    original = dict(node_mod.TOOL_BY_NAME)
    fake_search = FakeTool(lambda args: search_exc if search_exc else search_out)
    fake_detail = FakeTool(lambda args: "商品（测试蓝牙耳机，id=101）的详细信息："
                                       "规格：黑色；类别：耳机；价格：199元；销量：10；库存：5。")
    fake_review = FakeTool(lambda args: "商品 （测试蓝牙耳机） 的评价：共 2 条，平均 4.5 分。"
                                       "星级分布：5星 1条，4星 1条。")
    node_mod.TOOL_BY_NAME.clear()
    node_mod.TOOL_BY_NAME.update({
        "search_products": fake_search,
        "get_product_detail": fake_detail,
        "get_review_summary": fake_review,
    })

    def restore():
        node_mod.TOOL_BY_NAME.clear()
        node_mod.TOOL_BY_NAME.update(original)

    return {"fake_search": fake_search, "fake_detail": fake_detail,
            "fake_review": fake_review}, restore


def _search_intent(category="耳机", price_max=300):
    return Intent(
        goal="search",
        normalized_query="蓝牙耳机",
        constraints=IntentConstraints(category=category, price_max=price_max),
    )


def _search_plan():
    return Plan(steps=[PlanStep(
        step_id="s1", tool="search_products",
        args={"query": "蓝牙耳机", "category": "耳机", "price_max": 300},
    )])


async def run_graph(*, parser, planner, responder, focus_store=None, state=None, context=None):
    graph = build_graph(
        parser_llm=parser,
        planner_llm=planner,
        responder_llm=responder,
        focus_store=focus_store,
    )
    return await graph.ainvoke(
        state or {"messages": [HumanMessage(content="我想买蓝牙耳机，预算300")]},
        context={**CTX, **(context or {})},
    )


def check_happy_path():
    tools, restore = _install_fake_tools()
    try:
        parser = FakeStructuredLLM(_search_intent())
        planner = FakeStructuredLLM(_search_plan())
        responder = FakeResponderLLM(ANSWER_TEXT)
        store = FakeFocusStore()
        out = asyncio.run(run_graph(parser=parser, planner=planner,
                                    responder=responder, focus_store=store))
        assert out["final_status"] == "SENT", out["final_status"]
        assert out["failure_code"] is None
        assert out["phase"] == "done"
        assert out["messages"][-1].content == ANSWER_TEXT
        assert out["evidence"][0]["kind"] == "product"
        assert out["evidence"][0]["product_id"] == 101
        assert out["evidence"][0]["price"] == 199.0
        assert tools["fake_search"].calls[0]["query"] == "蓝牙耳机"
        assert len(planner.calls) == 1
        assert len(store.calls) == 1
        assert store.calls[0][0] == 7
        assert store.calls[0][1]["last_turn_id"] == 11
    finally:
        restore()


def check_parser_failure():
    tools, restore = _install_fake_tools()
    try:
        parser = FakeStructuredLLM(exc=RuntimeError("bad schema"))
        planner = FakeStructuredLLM(_search_plan())
        responder = FakeResponderLLM(ANSWER_TEXT)
        store = FakeFocusStore()
        out = asyncio.run(run_graph(parser=parser, planner=planner,
                                    responder=responder, focus_store=store))
        assert out["final_status"] == "FAILED"
        assert out["failure_code"] == "parser_invalid"
        assert out["messages"][-1].content == "助手暂时不可用，请稍后再试。"
        assert planner.calls == [] and responder.calls == [] and store.calls == []
    finally:
        restore()


def check_planner_failure():
    tools, restore = _install_fake_tools()
    try:
        parser = FakeStructuredLLM(_search_intent())
        planner = FakeStructuredLLM(exc=RuntimeError("bad plan"))
        responder = FakeResponderLLM(ANSWER_TEXT)
        store = FakeFocusStore()
        out = asyncio.run(run_graph(parser=parser, planner=planner,
                                    responder=responder, focus_store=store))
        assert out["final_status"] == "FAILED"
        assert out["failure_code"] == "planner_invalid"
        assert out["messages"][-1].content == "助手暂时不可用，请稍后再试。"
        assert responder.calls == [] and store.calls == []
    finally:
        restore()


def check_fabricated_answer_fallback():
    tools, restore = _install_fake_tools()
    try:
        parser = FakeStructuredLLM(_search_intent())
        planner = FakeStructuredLLM(_search_plan())
        # 回答里的 999/123 不在本轮工具结果/焦点中 → verify_answer 拦截
        responder = FakeResponderLLM("999｜编造商品｜123元")
        store = FakeFocusStore()
        out = asyncio.run(run_graph(parser=parser, planner=planner,
                                    responder=responder, focus_store=store))
        assert out["final_status"] == "FAILED"
        assert out["failure_code"] == "fabrication", out["failure_code"]
        assert out["messages"][-1].content == "商品检索暂时异常，请稍后再试。"
        assert len(responder.calls) == 1, "不允许回答重答"
        assert store.calls == [], "失败不落焦点"
        assert out["answer_violations"], out["answer_violations"]
    finally:
        restore()


def check_constraint_replan_then_fallback():
    tools, restore = _install_fake_tools(
        search_out="检索方向：蓝牙耳机\n101｜测试蓝牙耳机｜500元｜分类耳机 | 黑色"
    )
    try:
        parser = FakeStructuredLLM(_search_intent(price_max=300))
        planner = FakeStructuredLLM(_search_plan())
        responder = FakeResponderLLM(ANSWER_TEXT)
        store = FakeFocusStore()
        out = asyncio.run(run_graph(parser=parser, planner=planner,
                                    responder=responder, focus_store=store))
        assert out["final_status"] == "FAILED"
        assert out["failure_code"] == "constraint_unsatisfied", out["failure_code"]
        assert out["messages"][-1].content == "没有找到完全符合条件的商品，请调整预算或筛选条件后重试。"
        assert out["replan_count"] == 1, out["replan_count"]
        assert len(planner.calls) == 2, len(planner.calls)
        assert len(tools["fake_search"].calls) == 2
        assert responder.calls == [] and store.calls == []
    finally:
        restore()


def check_empty_plan_chitchat():
    tools, restore = _install_fake_tools()
    try:
        parser = FakeStructuredLLM(Intent(goal="chitchat", normalized_query=""))
        planner = FakeStructuredLLM(Plan(steps=[]))
        responder = FakeResponderLLM("你好！想找什么商品？")
        store = FakeFocusStore()
        out = asyncio.run(run_graph(parser=parser, planner=planner,
                                    responder=responder, focus_store=store))
        assert out["final_status"] == "SENT", out
        assert out["failure_code"] is None
        assert out["evidence"] == []
        assert tools["fake_search"].calls == []
        assert out["messages"][-1].content == "你好！想找什么商品？"
        assert len(store.calls) == 1
    finally:
        restore()


def check_prepare_invalid_messages():
    tools, restore = _install_fake_tools()
    try:
        parser = FakeStructuredLLM(_search_intent())
        planner = FakeStructuredLLM(_search_plan())
        responder = FakeResponderLLM(ANSWER_TEXT)
        store = FakeFocusStore()
        out = asyncio.run(run_graph(
            parser=parser, planner=planner, responder=responder, focus_store=store,
            state={"messages": [AIMessage(content="不是用户消息")]},
        ))
        assert out["final_status"] == "FAILED"
        assert out["failure_code"] == "internal_error", out["failure_code"]
        assert parser.calls == [] and planner.calls == [] and responder.calls == []
        assert store.calls == []
    finally:
        restore()


def check_focus_context_reaches_executor_tool():
    tools, restore = _install_fake_tools()
    try:
        seen = {}

        class FocusAwareTool:
            async def ainvoke(self, args):
                ctx = get_runtime().context
                seen["focus"] = ctx.get("focus") if isinstance(ctx, dict) else getattr(ctx, "focus", None)
                return SEARCH_TEXT

        node_mod.TOOL_BY_NAME["search_products"] = FocusAwareTool()
        parser = FakeStructuredLLM(_search_intent())
        planner = FakeStructuredLLM(_search_plan())
        responder = FakeResponderLLM(ANSWER_TEXT)
        focus = {"current": {"items": [{"id": 101, "name": "测试蓝牙耳机", "price": 199.0}]}}
        out = asyncio.run(run_graph(
            parser=parser, planner=planner, responder=responder,
            focus_store=FakeFocusStore(), context={"focus": focus},
        ))
        assert out["final_status"] == "SENT"
        assert seen.get("focus") == focus, seen
    finally:
        restore()


async def _collect_sse(agent_obj, focus=None, user_message="我想买蓝牙耳机，预算300",
                       turn_id=11, conversation_id=7):
    from app.routes.stream import sse_events
    return [f async for f in sse_events(
        agent_obj=agent_obj,
        messages=[("user", user_message)],
        focus=focus,
        redis=FakeRedis(),
        key="k",
        turn_id=turn_id,
        user_message=user_message,
        conversation_id=conversation_id,
        user_id=8,
        heartbeat_s=5,
    )]


class FakeRedis:
    def __init__(self):
        self.store = {}

    async def get(self, key):
        return self.store.get(key)

    async def eval(self, script, numkeys, key, payload, turn, ttl):
        self.store[key] = payload
        return 1


def _parse_frames(frames):
    out = []
    for raw in frames:
        if raw.startswith(":"):
            continue
        event = data = None
        for line in raw.splitlines():
            if line.startswith("event:"):
                event = line[6:].strip()
            elif line.startswith("data:"):
                data = json.loads(line[5:].strip())
        out.append((event, data))
    return out


def check_stream_final_answer_only():
    events = [
        ("messages", (AIMessageChunk(content="parser 内部内容"), {"langgraph_node": "parser"})),
        ("messages", (AIMessageChunk(content="你好"), {"langgraph_node": "responder"})),
        ("messages", (AIMessageChunk(content="呀"), {"langgraph_node": "responder"})),
        ("values", {
            "messages": [HumanMessage("hi"), AIMessage("你好呀")],
            "final_status": "SENT", "phase": "done",
            "failure_code": None,
        }),
    ]

    class FakeGraphAgent:
        async def astream(self, *args, **kwargs):
            for ev in events:
                yield ev

    frames = asyncio.run(_collect_sse(FakeGraphAgent()))
    evs = _parse_frames(frames)
    assert [e for e, _ in evs] == ["start", "done"], evs
    assert evs[-1][1] == {"content": "你好呀", "status": "SENT"}, evs[-1]
    print("OK stream：正文仅来自已完成校验的最终 state")


def check_stream_failed_draft_never_sent():
    fallback_text = "商品检索暂时异常，请稍后再试。"
    events = [
        ("messages", (AIMessageChunk(content="999｜编造商品｜123元"), {"langgraph_node": "responder"})),
        ("values", {
            "messages": [HumanMessage("hi"),
                         ToolMessage(content=SEARCH_TEXT, tool_call_id="t1", name="search_products"),
                         AIMessage(fallback_text)],
            "final_status": "FAILED", "phase": "done",
            "failure_code": "fabrication",
            "answer_violations": [{"code": "unknown_id", "detail": "unknown_id:999"}],
        }),
    ]

    class FakeGraphAgent:
        async def astream(self, *args, **kwargs):
            for ev in events:
                yield ev

    frames = asyncio.run(_collect_sse(FakeGraphAgent()))
    evs = _parse_frames(frames)
    assert [e for e, _ in evs] == ["start", "done"], evs
    assert evs[-1][1] == {"content": fallback_text, "status": "FAILED"}, evs[-1]
    assert "编造商品" not in "".join(frames), frames
    print("OK stream FAILED：编造草稿从未发送，直接展示兜底文案")


def check_stream_failed_without_tokens_no_reset():
    fallback_text = "助手暂时不可用，请稍后再试。"
    events = [
        ("values", {
            "messages": [HumanMessage("hi"), AIMessage(fallback_text)],
            "final_status": "FAILED", "phase": "done",
            "failure_code": "parser_invalid",
        }),
    ]

    class FakeGraphAgent:
        async def astream(self, *args, **kwargs):
            for ev in events:
                yield ev

    frames = asyncio.run(_collect_sse(FakeGraphAgent()))
    evs = _parse_frames(frames)
    assert [e for e, _ in evs] == ["start", "done"], evs
    assert evs[-1][1] == {"content": fallback_text, "status": "FAILED"}, evs[-1]
    print("OK stream FAILED：未发 token 只 done(FAILED)")


def _build_checkpointed_graph(*, approval_tools=None, parser=None, planner=None,
                              responder=None, store=None):
    checkpointer = InMemorySaver()
    graph = build_graph(
        parser_llm=parser or FakeStructuredLLM(_search_intent()),
        planner_llm=planner or FakeStructuredLLM(_search_plan()),
        responder_llm=responder or FakeResponderLLM(ANSWER_TEXT),
        focus_store=store if store is not None else FakeFocusStore(),
        approval_tools=approval_tools,
        checkpointer=checkpointer,
    )
    return graph, checkpointer


def check_hitl_approve_resume():
    tools, restore = _install_fake_tools()
    try:
        store = FakeFocusStore()
        graph, _ = _build_checkpointed_graph(
            approval_tools={"search_products"}, store=store,
        )
        config = thread_config(7)
        first = asyncio.run(graph.ainvoke(
            {"messages": [HumanMessage(content="我想买蓝牙耳机，预算300")]},
            config=config, context=CTX,
        ))
        assert first["final_status"] == "AWAITING", first["final_status"]
        assert first.get("approval", {}).get("status") == "pending"
        assert "__interrupt__" in first
        assert first["messages"][-1].content.startswith("以下操作需要你确认后才会执行")
        assert tools["fake_search"].calls == [], "暂停时不能执行工具"

        async def snapshot_and_resume():
            snap = await graph.aget_state(config)
            assert snap.interrupts, snap
            assert snap.next == ("approval_wait",), snap.next
            resumed = await graph.ainvoke(Command(resume="确认"), config=config, context=CTX)
            return snap, resumed

        snap, resumed = asyncio.run(snapshot_and_resume())
        assert resumed["final_status"] == "SENT", resumed["final_status"]
        assert resumed["approval"]["status"] == "approved"
        assert resumed["approval"]["decision"] == "确认"
        assert len(tools["fake_search"].calls) == 1
        assert resumed["messages"][-1].content == ANSWER_TEXT
        assert len(store.calls) == 1
        human_msgs = [m for m in resumed["messages"] if isinstance(m, HumanMessage)]
        assert [m.content for m in human_msgs] == ["我想买蓝牙耳机，预算300", "确认"]
    finally:
        restore()


def check_hitl_reject_and_ambiguous():
    for reply in ("取消", "换成别的"):
        tools, restore = _install_fake_tools()
        try:
            store = FakeFocusStore()
            graph, _ = _build_checkpointed_graph(
                approval_tools={"search_products"}, store=store,
            )
            config = thread_config(8)
            first = asyncio.run(graph.ainvoke(
                {"messages": [HumanMessage(content="我想买蓝牙耳机，预算300")]},
                config=config, context=CTX,
            ))
            assert first["final_status"] == "AWAITING"
            out = asyncio.run(graph.ainvoke(Command(resume=reply), config=config, context=CTX))
            assert out["final_status"] == "CANCELLED", out["final_status"]
            assert out["approval"]["status"] == "rejected"
            assert tools["fake_search"].calls == [], "未确认时不能执行工具"
            assert "已取消" in out["messages"][-1].content
            # 失败/取消路径也走 finalize；CANCELLED 允许落焦点（当前用户取消是一条正常回复）
            assert len(store.calls) == 1
        finally:
            restore()


def check_stream_real_langchain_progress():
    """真实编译图中，LangChain 分段正文被缓冲，工具和校验进度仍可独立发送。"""
    from langchain_core.language_models.fake_chat_models import GenericFakeChatModel

    tools, restore = _install_fake_tools()
    try:
        responder = GenericFakeChatModel(messages=iter([AIMessage(content=ANSWER_TEXT)]))
        graph, _ = _build_checkpointed_graph(
            responder=responder,
            store=FakeFocusStore(),
        )

        async def flow():
            frames = await _collect_sse(graph, user_message="我想买蓝牙耳机，预算300",
                                        turn_id=31, conversation_id=17)
            return _parse_frames(frames)

        evs = asyncio.run(flow())
        assert evs[0][0] == "start" and evs[-1][0] == "done", [e for e, _ in evs]
        assert [e for e, _ in evs] == ["start", "tool", "progress", "progress", "done"], evs
        assert evs[1][1] == {"name": "search_products"}, evs
        assert evs[2][1] == {"stage": "responding"}, evs
        assert evs[3][1] == {"stage": "verifying"}, evs
        assert evs[-1][1]["content"] == ANSWER_TEXT, evs[-1]

        bad_answer = "101｜测试蓝牙耳机｜999元"
        bad_graph, _ = _build_checkpointed_graph(
            responder=GenericFakeChatModel(messages=iter([AIMessage(content=bad_answer)])),
        )
        frames = asyncio.run(_collect_sse(bad_graph, conversation_id=18))
        assert bad_answer not in "".join(frames), frames
        assert _parse_frames(frames)[-1][1]["status"] == "FAILED", frames
        print("OK 真实 LangGraph 分段回答：价格校验失败时草稿从未发送")
    finally:
        restore()


def check_stream_progress_before_tool_completes():
    tools, restore = _install_fake_tools()

    async def flow():
        from app.routes.stream import sse_events

        release = asyncio.Event()
        original = tools["fake_search"].ainvoke

        async def slow_tool(args):
            await release.wait()
            return await original(args)

        tools["fake_search"].ainvoke = slow_tool
        graph, _ = _build_checkpointed_graph()
        stream = sse_events(
            agent_obj=graph, messages=[("user", "查询耳机")], focus=None,
            redis=None, key="k", turn_id=1, user_message="查询耳机", conversation_id=1,
            heartbeat_s=1, max_seconds=5,
        )
        try:
            assert _parse_frames([await anext(stream)])[0][0] == "start"
            progress = await asyncio.wait_for(anext(stream), timeout=2)
            assert _parse_frames([progress]) == [("tool", {"name": "search_products"})]
            assert not tools["fake_search"].calls, "必须在工具返回之前发送进度"
            release.set()
            rest = [frame async for frame in stream]
            events = _parse_frames(rest)
            assert [e for e, _ in events] == ["progress", "progress", "done"], events
            assert events[-1][1]["content"] == ANSWER_TEXT
        finally:
            release.set()
            await stream.aclose()

    try:
        asyncio.run(flow())
        print("OK 真实图在查询结束前实时发送 tool 进度")
    finally:
        restore()


def check_prepare_run_thread_semantics():
    tools, restore = _install_fake_tools()
    try:
        graph, _ = _build_checkpointed_graph()
        config = thread_config(9)
        history = [("user", "上一轮"), ("assistant", "上一轮回答"), ("user", "本轮")]
        # 新 thread：传完整 DB 历史
        run_input, _cfg = asyncio.run(prepare_run(
            graph, messages=history, user_message="本轮", conversation_id=9,
        ))
        assert isinstance(run_input, dict) and len(run_input["messages"]) == 3, run_input
        # 运行一轮后，同 thread 下一轮只追加新消息
        asyncio.run(graph.ainvoke(
            {"messages": [HumanMessage(content="我想买蓝牙耳机，预算300")]},
            config=config, context=CTX,
        ))
        run_input2, _cfg2 = asyncio.run(prepare_run(
            graph, messages=history + [("user", "下一轮")], user_message="下一轮",
            conversation_id=9,
        ))
        assert isinstance(run_input2, dict)
        assert run_input2["messages"] == [("user", "下一轮")], run_input2
    finally:
        restore()


def check_stream_hitl_pause_and_resume():
    tools, restore = _install_fake_tools()
    try:
        store = FakeFocusStore()
        graph, _ = _build_checkpointed_graph(
            approval_tools={"search_products"}, store=store,
        )
        # 用真实编译图 + InMemorySaver 走 sse_events，验证暂停/恢复与流式协议
        message = "我想买蓝牙耳机，预算300"

        async def flow():
            frames1 = await _collect_sse(
                graph, user_message=message, turn_id=21, conversation_id=7,
            )
            evs1 = _parse_frames(frames1)
            assert [e for e, _ in evs1] == ["start", "done"], evs1
            assert evs1[-1][1]["status"] == "SENT", evs1[-1]
            assert evs1[-1][1]["content"].startswith("以下操作需要你确认后才会执行")
            snap = await graph.aget_state(thread_config(7))
            assert snap.interrupts, snap
            assert tools["fake_search"].calls == []

            frames2 = await _collect_sse(
                graph, user_message="确认", turn_id=22, conversation_id=7,
            )
            evs2 = _parse_frames(frames2)
            assert [e for e, _ in evs2] == ["start", "tool", "progress", "progress", "done"], evs2
            assert evs2[-1][1]["status"] == "SENT", evs2[-1]
            assert evs2[-1][1]["content"] == ANSWER_TEXT, evs2[-1]
            assert len(tools["fake_search"].calls) == 1
            assert len(store.calls) == 1

        asyncio.run(flow())
    finally:
        restore()


if __name__ == "__main__":
    check_happy_path()
    check_parser_failure()
    check_planner_failure()
    check_fabricated_answer_fallback()
    check_constraint_replan_then_fallback()
    check_empty_plan_chitchat()
    check_prepare_invalid_messages()
    check_focus_context_reaches_executor_tool()
    check_stream_final_answer_only()
    check_stream_failed_draft_never_sent()
    check_stream_failed_without_tokens_no_reset()
    check_hitl_approve_resume()
    check_hitl_reject_and_ambiguous()
    check_stream_real_langchain_progress()
    check_stream_progress_before_tool_completes()
    check_prepare_run_thread_semantics()
    check_stream_hitl_pause_and_resume()
    print("graph1 多 Agent 图自检全部通过")
