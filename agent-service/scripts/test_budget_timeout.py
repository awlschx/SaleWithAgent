# -*- coding: utf-8 -*-
"""B4 自检：LLM / embedding 超时配置 + 整轮预算（同步与 SSE）。

    python scripts/test_budget_timeout.py

不连网络：用假 agent / 假 Redis / 假上下文，把预算压到 0.2s 验证超时兜底。
"""
import asyncio
import os
import sys
import time
from pathlib import Path
from types import SimpleNamespace

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

import httpx  # noqa: E402

from app import turn_budget, tools  # noqa: E402
from app.DTO.chat_request import chat_request  # noqa: E402
from app.llm import LLM_MAX_RETRIES, LLM_TIMEOUT_S, llm  # noqa: E402
from app.routes import chat as chat_mod  # noqa: E402
from app.routes import stream as stream_mod  # noqa: E402


class SlowAgent:
    def __init__(self, delay=5.0):
        self.delay = delay

    async def ainvoke(self, *a, **k):
        await asyncio.sleep(self.delay)

    async def astream(self, *a, **k):
        await asyncio.sleep(self.delay)
        yield ("messages", None)   # 到不了


class RaisingAgent:
    async def ainvoke(self, *a, **k):
        raise RuntimeError("boom")


class SlowResolveAgent:
    """路由/checkpoint 阶段慢于整轮预算：必须在 resolve_run 之前建立绝对截止时间。"""

    def __init__(self, delay=5.0):
        self.delay = delay

    async def resolve_run(self, **kwargs):
        await asyncio.sleep(self.delay)
        raise AssertionError("resolve_run should have been cancelled by turn deadline")


class ResolvePlanAgent:
    """resolve_run 可用时记录 deadline 参数，验证绝对截止时间已传递到路由阶段。"""

    def __init__(self):
        self.seen_deadline = None

    async def resolve_run(self, **kwargs):
        self.seen_deadline = kwargs.get("deadline")
        return SimpleNamespace(
            graph=_DoneGraph(),
            run_input={"messages": [("user", "hi")]},
            run_config={},
            context={},
        )


class _DoneGraph:
    async def astream(self, *args, **kwargs):
        from langchain_core.messages import AIMessage

        yield "values", {"messages": [AIMessage("ok")], "final_status": "SENT", "phase": "done"}


class FakeRedis:
    async def get(self, key):
        return None

    async def eval(self, *a, **k):
        return 1


class FakeHist:
    degraded = False
    state = "ok"
    detail = None
    messages = []


async def fake_fetch_history(*a, **k):
    return FakeHist()


async def fake_get_redis():
    return FakeRedis()


def make_req(msg="hi"):
    return chat_request.model_validate({
        "message": msg, "conversationId": 1, "currentMessageId": 2, "userId": 8,
    })


def check_llm_config():
    # ChatOpenAI 把 timeout/max_retries 传给根 OpenAI 客户端
    assert LLM_TIMEOUT_S == llm.root_async_client.timeout, (LLM_TIMEOUT_S, llm.root_async_client.timeout)
    assert LLM_MAX_RETRIES == llm.root_async_client.max_retries
    assert tools.EMBED_TIMEOUT_S == tools.embed_model.request_timeout
    assert tools.EMBED_MAX_RETRIES == tools.embed_model.max_retries
    assert 0 < turn_budget.TURN_BUDGET_S < 60, turn_budget.TURN_BUDGET_S
    print(f"OK LLM timeout={LLM_TIMEOUT_S}s retries={LLM_MAX_RETRIES}；"
          f"embed timeout={tools.EMBED_TIMEOUT_S}s；整轮预算={turn_budget.TURN_BUDGET_S}s")


def check_timeout_matcher():
    assert turn_budget.is_timeout_error(TimeoutError("x"))
    assert turn_budget.is_timeout_error(httpx.ReadTimeout("x"))

    class APITimeoutError(Exception):
        pass

    try:
        try:
            raise APITimeoutError("x")
        except Exception as inner:
            raise RuntimeError("wrapped") from inner
    except Exception as e:
        assert turn_budget.is_timeout_error(e), "应沿 cause 链识别 APITimeoutError"
    assert not turn_budget.is_timeout_error(RuntimeError("x"))
    print("OK 超时异常识别（TimeoutError / httpx / 包装的 APITimeoutError）")


def run_chat_with(agent_obj, budget=0.2):
    orig_budget = turn_budget.TURN_BUDGET_S
    orig = (chat_mod.agent, chat_mod.get_redis, chat_mod.fetch_history, chat_mod.get_client)
    turn_budget.TURN_BUDGET_S = budget
    chat_mod.agent = agent_obj
    chat_mod.get_redis = fake_get_redis
    chat_mod.fetch_history = fake_fetch_history
    chat_mod.get_client = lambda: object()
    try:
        return asyncio.run(chat_mod.chat(make_req()))
    finally:
        turn_budget.TURN_BUDGET_S = orig_budget
        chat_mod.agent, chat_mod.get_redis, chat_mod.fetch_history, chat_mod.get_client = orig


def check_sync_turn_budget():
    t0 = time.monotonic()
    resp = run_chat_with(SlowAgent(5), budget=0.2)
    elapsed = time.monotonic() - t0
    assert resp.content == turn_budget.TURN_TIMEOUT_FALLBACK, resp
    assert resp.status == "FAILED", resp
    assert elapsed < 1.5, f"超时返回太慢: {elapsed:.2f}s"

    resp = run_chat_with(RaisingAgent(), budget=5)
    assert resp.content == turn_budget.AGENT_ERROR_FALLBACK, resp
    assert resp.status == "FAILED", resp
    print(f"OK 同步整轮预算：0.2s 预算在 {elapsed:.2f}s 内返回超时 FAILED；上游异常返回通用 FAILED")


def run_stream_with(agent_obj, budget=0.2):
    orig_budget = turn_budget.TURN_BUDGET_S
    orig = (stream_mod.agent, stream_mod.get_redis, stream_mod.fetch_history, stream_mod.get_client,
            stream_mod.fetch_user_profile_snapshot, stream_mod.search_user_memories)

    async def _get_redis():
        return FakeRedis()

    turn_budget.TURN_BUDGET_S = budget
    stream_mod.agent = agent_obj
    stream_mod.get_redis = _get_redis
    stream_mod.fetch_history = fake_fetch_history
    stream_mod.get_client = lambda: object()

    async def _profile(**kwargs):
        return None

    async def _memories(*args, **kwargs):
        return []

    stream_mod.fetch_user_profile_snapshot = _profile
    stream_mod.search_user_memories = _memories

    async def _collect():
        resp = await stream_mod.chat_stream(make_req())
        parts = []
        async for chunk in resp.body_iterator:
            parts.append(chunk if isinstance(chunk, str) else chunk.decode())
        return "".join(parts)

    try:
        return asyncio.run(_collect())
    finally:
        turn_budget.TURN_BUDGET_S = orig_budget
        (stream_mod.agent, stream_mod.get_redis, stream_mod.fetch_history, stream_mod.get_client,
         stream_mod.fetch_user_profile_snapshot, stream_mod.search_user_memories) = orig


def check_stream_turn_budget():
    t0 = time.monotonic()
    text = run_stream_with(SlowAgent(5), budget=0.2)
    elapsed = time.monotonic() - t0
    assert "event: start" in text and "event: error" in text, text
    assert "超时" in text, text
    assert elapsed < 1.5, f"流式超时返回太慢: {elapsed:.2f}s"
    print(f"OK 流式整轮预算：0.2s 预算在 {elapsed:.2f}s 内发 start + error(超时)，不拖到心跳/300s")


def check_stream_resolve_timeout():
    """resolve_run（意图路由/checkpoint 读取）必须共享整轮绝对截止时间，不能先突破预算。"""
    t0 = time.monotonic()
    text = run_stream_with(SlowResolveAgent(5), budget=0.2)
    elapsed = time.monotonic() - t0
    assert "event: start" in text and "event: error" in text, text
    assert "超时" in text, text
    assert elapsed < 1.5, f"路由阶段超时返回太慢: {elapsed:.2f}s"

    probe = ResolvePlanAgent()
    text = run_stream_with(probe, budget=5)
    assert probe.seen_deadline is not None, "resolve_run 应收到绝对截止时间 deadline"
    assert "event: done" in text, text
    print("OK 全链路绝对截止：resolve_run 路由/checkpoint 也受预算约束，deadline 传入路由阶段")


def check_sse_heartbeat_unchanged():
    """预算内仍按心跳发 ping（验证预算分支没有破坏原心跳）。"""
    import json as _json

    class PingAgent:
        def __init__(self):
            self.n = 0

        async def astream(self, *a, **k):
            await asyncio.sleep(0.08)
            yield ("messages", (__import__("langchain_core.messages", fromlist=["AIMessageChunk"]).AIMessageChunk(content="慢"), {}))
            self.n += 1

    class FakeRedis2(FakeRedis):
        pass

    async def _collect():
        from app.routes.stream import sse_events
        frames = []
        async for f in sse_events(
            agent_obj=PingAgent(), messages=[("user", "hi")], focus=None,
            redis=FakeRedis2(), key="k", turn_id=1, user_message="hi", conversation_id=1,
            heartbeat_s=0.01, max_seconds=5,
        ):
            frames.append(f)
        return frames

    frames = asyncio.run(_collect())
    assert any(f.startswith(":") for f in frames), "预算内应按心跳发 ping"
    assert "event: done" in "".join(frames), frames
    print("OK 预算内心跳/正常完成不受影响")


if __name__ == "__main__":
    check_llm_config()
    check_timeout_matcher()
    check_sync_turn_budget()
    check_stream_turn_budget()
    check_stream_resolve_timeout()
    check_sse_heartbeat_unchanged()
    print("B4 超时 / 整轮预算自检全部通过")
