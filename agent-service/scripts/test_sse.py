# -*- coding: utf-8 -*-
"""SSE 端点自检：不联网、不调模型，用假 agent/假 Redis 验协议与编排。

    python scripts/test_sse.py

覆盖：帧编码、tool/progress、校验后发送正文、编造拦截、心跳、焦点落盘、路由注册。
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
# 导入链会构造 embedding/agent，但不会发网络请求；给个假 key 只为过 import 期校验
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

from langchain_core.messages import AIMessage, AIMessageChunk, HumanMessage, ToolMessage  # noqa: E402

from app.routes.stream import Ids, frame, sse_events, text_of  # noqa: E402


class FakeAgent:
    def __init__(self, events, delay: float = 0.0):
        self.events = events
        self.delay = delay

    async def astream(self, *args, **kwargs):
        for ev in self.events:
            if self.delay:
                await asyncio.sleep(self.delay)
            yield ev


class FakeRedis:
    def __init__(self):
        self.store = {}

    async def get(self, key):
        return self.store.get(key)

    async def eval(self, script, numkeys, key, payload, turn, ttl):
        self.store[key] = payload
        return 1

    async def set(self, key, payload, ex=None):
        self.store[key] = payload


async def collect(**kwargs) -> list[str]:
    return [f async for f in sse_events(**kwargs)]


def parse(frames: list[str]) -> list[tuple[str, dict]]:
    out = []
    for raw in frames:
        if raw.startswith(":"):          # 心跳注释帧
            continue
        event, data = None, None
        for line in raw.splitlines():
            if line.startswith("event:"):
                event = line[6:].strip()
            elif line.startswith("data:"):
                data = json.loads(line[5:].strip())
        out.append((event, data))
    return out


def check_frame():
    f = frame("token", {"text": "你好"}, 3)
    assert f.endswith("\n\n"), repr(f)
    assert f.startswith("id: 3\nevent: token\n"), repr(f)
    assert "你好" in f, "ensure_ascii=False 才能直出中文"
    ids = Ids()
    assert (ids.next(), ids.next()) == (1, 2)
    print("OK frame / id 递增")


def check_text_of():
    assert text_of(AIMessageChunk(content="abc")) == "abc"
    assert text_of(AIMessageChunk(content=[{"type": "text", "text": "a"}, "b"])) == "ab"
    print("OK text_of 两种 content 形态")


def check_happy_path():
    events = [
        ("messages", (AIMessageChunk(content="你"), {})),
        ("messages", (AIMessageChunk(content="好呀"), {})),
        ("values", {"messages": [HumanMessage("你好"), AIMessage("你好呀")]}),
    ]
    redis = FakeRedis()
    frames = asyncio.run(collect(
        agent_obj=FakeAgent(events), messages=[("user", "你好")], focus=None,
        redis=redis, key="focus:{1}", turn_id=9, user_message="你好",
        conversation_id=1, user_id=8, heartbeat_s=5,
    ))
    evs = parse(frames)
    assert [e for e, _ in evs] == ["start", "done"], evs
    assert evs[0][1]["conversation_id"] == 1
    assert evs[-1][1] == {"content": "你好呀", "status": "SENT"}
    stored = json.loads(redis.store["focus:{1}"])
    assert stored["last_turn_id"] == 9, stored
    print("OK 正常流：最终正文通过 done 发送，焦点已落盘")


def check_tool_event_and_dedupe():
    tc = {"name": "search_products", "args": "", "id": "call_1", "index": 0}
    events = [
        ("messages", (AIMessageChunk(content="", tool_call_chunks=[tc]), {})),
        ("messages", (AIMessageChunk(content="", tool_call_chunks=[tc]), {})),  # 续块
        ("messages", (AIMessageChunk(content="找到 3 件"), {})),
        ("values", {"messages": [HumanMessage("耳机"), AIMessage("找到 3 件")]}),
    ]
    frames = asyncio.run(collect(
        agent_obj=FakeAgent(events), messages=[("user", "耳机")], focus=None,
        redis=FakeRedis(), key="k", turn_id=1, user_message="耳机", conversation_id=1,
        heartbeat_s=5,
    ))
    evs = parse(frames)
    tools = [d for e, d in evs if e == "tool"]
    assert tools == [{"name": "search_products"}], tools      # 同一个 call 只报一次
    assert [e for e, _ in evs][-1] == "done"
    print("OK tool 事件 + 续块去重")


def check_fabrication_never_sent():
    text = "1203｜真丝围巾｜298元"
    events = [
        ("messages", (AIMessageChunk(content=text), {})),
        ("values", {"messages": [HumanMessage("有气质"), AIMessage(text)]}),
    ]
    redis = FakeRedis()
    frames = asyncio.run(collect(
        agent_obj=FakeAgent(events), messages=[("user", "有气质")], focus=None,
        redis=redis, key="k", turn_id=2, user_message="我想买点有气质的", conversation_id=1,
        heartbeat_s=5,
    ))
    evs = parse(frames)
    assert [e for e, _ in evs] == ["start", "done"], evs
    assert evs[-1][1]["status"] == "FAILED"
    assert text not in "".join(frames), frames
    assert not redis.store, "编造拦截后不该落焦点"
    print("OK 编造正文从未发送，直接 done(FAILED)，且不落焦点")


def check_context_grounded_stream():
    """没调工具但引用焦点里展示过的商品（重复提问/追问）→ 不能 reset。"""
    text = "1203｜真丝围巾｜298元"
    focus = {"current": {"items": [{"id": 1203, "name": "真丝围巾", "price": 298.0}]}}
    events = [
        ("messages", (AIMessageChunk(content=text), {})),
        ("values", {"messages": [HumanMessage("刚才那款多少钱"), AIMessage(text)]}),
    ]
    redis = FakeRedis()
    frames = asyncio.run(collect(
        agent_obj=FakeAgent(events), messages=[("user", "刚才那款多少钱")], focus=focus,
        redis=redis, key="k", turn_id=5, user_message="刚才那款多少钱", conversation_id=1,
        heartbeat_s=5,
    ))
    evs = parse(frames)
    assert [e for e, _ in evs] == ["start", "done"], evs
    assert evs[-1][1]["status"] == "SENT"
    print("OK 引用焦点里已展示商品不算编造（不 reset）")


def check_heartbeat():
    events = [
        ("messages", (AIMessageChunk(content="慢"), {})),
        ("values", {"messages": [HumanMessage("hi"), AIMessage("慢")]}),
    ]
    frames = asyncio.run(collect(
        agent_obj=FakeAgent(events, delay=0.08), messages=[("user", "hi")], focus=None,
        redis=FakeRedis(), key="k", turn_id=3, user_message="hi", conversation_id=1,
        heartbeat_s=0.01,
    ))
    pings = [f for f in frames if f.startswith(":")]
    assert pings, "空档超过心跳间隔时必须发 : ping"
    evs = parse(frames)
    assert [e for e, _ in evs][0] == "start" and evs[-1][0] == "done"
    print(f"OK 心跳（{len(pings)} 次 ping）")


def check_error_frame():
    """agent 抛异常时：不能断连接，要发 error 帧（200 已发出，无法改状态码）。"""
    class BrokenAgent:
        async def astream(self, *args, **kwargs):
            raise RuntimeError("boom")
            yield  # noqa: unreachable —— 有 yield 才是 async generator

    frames = asyncio.run(collect(
        agent_obj=BrokenAgent(), messages=[("user", "hi")], focus=None,
        redis=FakeRedis(), key="k", turn_id=4, user_message="hi", conversation_id=1,
        heartbeat_s=5,
    ))
    evs = parse(frames)
    assert [e for e, _ in evs] == ["start", "error"], evs
    assert evs[1][1]["message"], evs
    print("OK 异常 → error 帧（不掐连接）")


def check_stream_skips_tool_messages():
    """LangGraph 的 messages 流模式也会发 ToolMessage；工具结果/工具报错不能当 token 喷给用户。"""
    tool_ok = "检索方向：跑步机\n1101｜某跑步机｜999元"
    tool_err = "Error invoking tool 'search_products' with kwargs {'query': '跳绳'} Please fix the error and try again."
    events = [
        ("messages", (AIMessageChunk(content="我先查一下。"), {})),
        ("messages", (ToolMessage(content=tool_ok, tool_call_id="t1", name="search_products"), {})),
        ("messages", (ToolMessage(content=tool_err, tool_call_id="t2", name="search_products"), {})),
        ("messages", (AIMessageChunk(content="一共找到 1 件。"), {})),
        ("values", {"messages": [
            HumanMessage("减肥设备"),
            AIMessage(content="我先查一下。"),
            ToolMessage(content=tool_ok, tool_call_id="t1", name="search_products"),
            ToolMessage(content=tool_err, tool_call_id="t2", name="search_products"),
            AIMessage(content="一共找到 1 件。"),
        ]}),
    ]
    frames = asyncio.run(collect(
        agent_obj=FakeAgent(events), messages=[("user", "减肥设备")], focus=None,
        redis=FakeRedis(), key="k", turn_id=6, user_message="减肥设备", conversation_id=1,
        heartbeat_s=5,
    ))
    evs = parse(frames)
    assert [e for e, _ in evs] == ["start", "done"], evs
    assert evs[-1][1]["content"] == "一共找到 1 件。"
    assert "检索方向" not in "".join(frames) and "Error invoking tool" not in "".join(frames)
    print("OK ToolMessage（工具结果/工具报错）不对外发送，使用最终消息")


def check_sensitive_drafts_never_exposed():
    cases = [
        ("订单一共999元", "核对后订单金额为199元。", "SENT", "get_order_detail"),
        ("一定可以退款", "售后信息核验异常，请稍后再试或联系平台人工客服。", "FAILED", "precheck_after_sale"),
        ("已经取消订单", "操作结果暂时无法确认，请查看订单。", "SENT", "write:order_cancel"),
    ]
    for draft, final, status, tool in cases:
        events = [
            ("custom", {"type": "tool_start", "name": tool}),
            ("custom", {"type": "answer_progress", "stage": "responding"}),
            ("messages", (AIMessageChunk(content=draft[:3]), {"langgraph_node": "responder"})),
            ("messages", (AIMessageChunk(content=draft[3:]), {"langgraph_node": "responder"})),
            ("values", {"messages": [AIMessage(draft)], "final_status": "PENDING", "phase": "responding"}),
            ("custom", {"type": "answer_progress", "stage": "verifying"}),
            ("values", {"messages": [AIMessage(draft), AIMessage(final)], "final_status": status, "phase": "done",
                        "failure_code": "after_sale_answer_invalid" if status == "FAILED" else None}),
        ]
        frames = asyncio.run(collect(
            agent_obj=FakeAgent(events), messages=[("user", "帮我查询")], focus=None,
            redis=FakeRedis(), key="k", turn_id=1, user_message="帮我查询", conversation_id=1,
        ))
        evs = parse(frames)
        assert [e for e, _ in evs] == ["start", "tool", "progress", "progress", "done"], evs
        assert evs[1][1] == {"name": tool}
        assert evs[-1][1] == {"content": final, "status": status}, evs
        assert draft not in "".join(frames), frames
    print("OK 金额、售后资格、操作结果仅展示最终校验后的内容")


def check_incomplete_or_timed_out_graph_never_exposes_draft():
    draft = "退款已成功，金额为999元"
    pending = [
        ("messages", (AIMessageChunk(content=draft), {"langgraph_node": "responder"})),
        ("values", {"messages": [AIMessage(draft)], "final_status": "PENDING", "phase": "verifying"}),
    ]
    frames = asyncio.run(collect(
        agent_obj=FakeAgent(pending), messages=[("user", "退款")], focus=None,
        redis=FakeRedis(), key="k", turn_id=1, user_message="退款", conversation_id=1,
    ))
    assert parse(frames)[-1][1]["status"] == "FAILED", frames
    assert draft not in "".join(frames), frames

    # 即使失败终态意外保留了模型草稿，SSE 也只能展示确定性兜底。
    finished = pending + [
        ("values", {"messages": [AIMessage(draft)], "final_status": "FAILED", "phase": "done",
                    "failure_code": "after_sale_answer_invalid"}),
    ]
    frames = asyncio.run(collect(
        agent_obj=FakeAgent(finished), messages=[("user", "退款")], focus=None,
        redis=FakeRedis(), key="k", turn_id=1, user_message="退款", conversation_id=1,
    ))
    assert parse(frames)[-1][1]["status"] == "FAILED", frames
    assert draft not in "".join(frames), frames

    class InterruptedAgent:
        async def astream(self, *args, **kwargs):
            for event in pending:
                yield event
            await asyncio.sleep(10)

    frames = asyncio.run(collect(
        agent_obj=InterruptedAgent(), messages=[("user", "退款")], focus=None,
        redis=FakeRedis(), key="k", turn_id=1, user_message="退款", conversation_id=1,
        heartbeat_s=0.01, max_seconds=0.05,
    ))
    assert parse(frames)[-1][0] == "error", frames
    assert draft not in "".join(frames), frames
    print("OK 图未完成或超时，未校验正文不会泄露")


def check_route_registered():
    from app.main import app
    # FastAPI 0.165 / Starlette 1.10 的 include_router 不再把子路由摊平到 app.routes，
    # 而是包一层 _IncludedRouter，所以用 openapi 的 paths 判断（它会把子路由展开）。
    paths = set(app.openapi().get("paths") or {})
    assert "/agent/chat/stream" in paths, paths
    print("OK 路由已挂载 /agent/chat/stream")


if __name__ == "__main__":
    check_frame()
    check_text_of()
    check_happy_path()
    check_tool_event_and_dedupe()
    check_fabrication_never_sent()
    check_context_grounded_stream()
    check_heartbeat()
    check_error_frame()
    check_stream_skips_tool_messages()
    check_sensitive_drafts_never_exposed()
    check_incomplete_or_timed_out_graph_never_exposes_draft()
    check_route_registered()
    print("SSE 自检全部通过")
