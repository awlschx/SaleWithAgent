# -*- coding: utf-8 -*-
"""Postgres checkpointer 集成自检（真实连库；需设置 CHECKPOINT_DB_URL）。

    CHECKPOINT_DB_URL=postgresql://agent@127.0.0.1:55432/agent_checkpoints \
        python scripts/test_graph1_postgres.py

覆盖：AsyncPostgresSaver 建表/初始化、会话级 thread 的 HITL 暂停与恢复、
runtime.init_runtime() 生命周期（打开连接池/编译图/关闭连接池）。
"""
import asyncio
import os
import sys
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "scripts"))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

DSN = os.environ.get("CHECKPOINT_DB_URL", "").strip()


async def check_postgres_hitl():
    import test_graph1 as t
    from langchain_core.messages import HumanMessage
    from langgraph.checkpoint.postgres.aio import AsyncPostgresSaver
    from langgraph.types import Command
    from psycopg.rows import dict_row
    from psycopg_pool import AsyncConnectionPool

    from app.graph1.graph import build_graph

    pool = AsyncConnectionPool(
        conninfo=DSN,
        min_size=1,
        max_size=2,
        open=False,
        kwargs={"autocommit": True, "prepare_threshold": 0, "row_factory": dict_row},
    )
    await pool.open(wait=True, timeout=10)
    saver = AsyncPostgresSaver(pool)
    await saver.setup()
    tools, restore = t._install_fake_tools()
    thread_id = f"conversation:test-{uuid.uuid4().hex}"
    config = {"configurable": {"thread_id": thread_id}, "recursion_limit": 20}
    try:
        store = t.FakeFocusStore()
        graph = build_graph(
            parser_llm=t.FakeStructuredLLM(t._search_intent()),
            planner_llm=t.FakeStructuredLLM(t._search_plan()),
            responder_llm=t.FakeResponderLLM(t.ANSWER_TEXT),
            focus_store=store,
            approval_tools={"search_products"},
            checkpointer=saver,
        )
        ctx = {**t.CTX, "conversation_id": 99}
        first = await graph.ainvoke(
            {"messages": [HumanMessage(content="我想买蓝牙耳机，预算300")]},
            config=config, context=ctx,
        )
        assert first["final_status"] == "AWAITING", first["final_status"]
        assert tools["fake_search"].calls == []
        snap = await graph.aget_state(config)
        assert snap.interrupts, snap
        assert snap.next == ("approval_wait",), snap.next

        out = await graph.ainvoke(Command(resume="确认"), config=config, context=ctx)
        assert out["final_status"] == "SENT", out["final_status"]
        assert out["approval"]["status"] == "approved"
        assert len(tools["fake_search"].calls) == 1
        assert out["messages"][-1].content == t.ANSWER_TEXT
        await saver.adelete_thread(thread_id)
    finally:
        restore()
        await pool.close()
    print("OK Postgres checkpointer：建表 + HITL 暂停/确认恢复 + thread 清理")


async def check_runtime_lifecycle():
    from app.graph1 import runtime

    await runtime.shutdown_runtime()
    graph = await runtime.init_runtime()
    assert graph is not None
    assert runtime.get_graph() is graph
    assert runtime.get_checkpointer() is not None
    snap = await graph.aget_state(runtime.thread_config(999999999))
    assert snap.next == (), snap.next
    await runtime.shutdown_runtime()
    try:
        runtime.get_graph()
        raise AssertionError("shutdown 后 get_graph 应报错")
    except RuntimeError:
        pass
    print("OK runtime 生命周期：Postgres checkpointer 初始化 + graph 编译 + 关闭")


async def main():
    if not DSN:
        print("SKIP：未设置 CHECKPOINT_DB_URL")
        return
    await check_postgres_hitl()
    await check_runtime_lifecycle()


if __name__ == "__main__":
    # Windows: psycopg async 需要 SelectorEventLoop，不能跑在默认的 ProactorEventLoop 上
    asyncio.run(main(), loop_factory=asyncio.SelectorEventLoop)
