# -*- coding: utf-8 -*-
"""graph1 多 Agent 图的运行时装配（进程级单例）。

- 会话级 thread_id = ``conversation:{conversation_id}``；checkpointer 持久化图状态与 HITL 中断；
- 生产 checkpointer = 独立 Postgres（AsyncPostgresSaver，ENV ``CHECKPOINT_DB_URL``）；
  未配置时本地/测试降级 InMemorySaver（生产 APP_ENV=production 必须配置 Postgres）；
- parser/planner 使用各自的结构化输出 runnable（Intent / Plan）；
- responder 使用普通 ChatOpenAI（不绑业务工具）；
- finalize 通过 focus_store 落焦点（Redis CAS），流式/同步路由无需再自己保存焦点。
"""
from __future__ import annotations

import asyncio
import os
import sys

from langgraph.checkpoint.memory import InMemorySaver
from langgraph.types import Command

from app.graph1.agents import ALL_AGENTS
from app.graph1.agent_slots import build_agent_parse_model
from app.graph1.dispatcher import AgentDispatcher
from app.graph1.coordinator import build_dag_coordinator
from app.graph1.graph import build_clarify_graph, build_graph
from app.graph1.intent import Intent
from app.graph1.plan import Plan
from app.graph1.router import AgentRouteResult, IntentRouter, SupervisorRouteResult
from app.llm import llm
from app.logging import log
from app.redis_client import get_redis
from app.save_focus import save_focus

# 进程级图 / checkpointer / 连接池；由 FastAPI lifespan 的 init_runtime 初始化
_graph = None
_checkpointer = None
_pool = None
_router = None
_dispatcher = None
_agent_graphs = None

THREAD_PREFIX = "conversation:"


async def default_focus_store(conversation_id: int, new_focus: dict) -> bool:
    """finalize 节点用的焦点落盘实现：与旧路由相同的 key 和 CAS 语义。"""
    redis = await get_redis()
    key = f"focus:{{{conversation_id}}}"
    return await save_focus(redis, key, new_focus)


def thread_config(conversation_id: int | None) -> dict:
    """会话级 thread 配置：同一会话多次请求共享图状态。"""
    return {
        "configurable": {"thread_id": f"{THREAD_PREFIX}{conversation_id}"},
        "recursion_limit": 20,
    }


def _approval_tools_from_env() -> frozenset[str]:
    raw = os.environ.get("APPROVAL_REQUIRED_TOOLS", "")
    return frozenset(x.strip() for x in raw.split(",") if x.strip())


async def init_runtime():
    """启动时调用：打开 Postgres 连接池/安装 schema，并编译带 checkpointer 的图。"""
    global _graph, _checkpointer, _pool, _router, _dispatcher, _agent_graphs

    if _graph is not None:
        return _graph

    dsn = os.environ.get("CHECKPOINT_DB_URL", "").strip()
    if dsn:
        # Windows 默认 ProactorEventLoop 不支持 psycopg async；给出明确启动提示而不是等连接池超时。
        if sys.platform == "win32":
            loop = asyncio.get_running_loop()
            if type(loop).__name__ == "ProactorEventLoop":
                raise RuntimeError(
                    "AsyncPostgresSaver 在 Windows 需要 SelectorEventLoop："
                    "请用 `python app/main.py`（reload）或 `uvicorn app.main:app --reload`"
                    "（workers>1）启动，或自定义 SelectorEventLoop。"
                )
        # 延迟导入：只有真正使用 Postgres 时才要求 psycopg 可用
        from langgraph.checkpoint.postgres.aio import AsyncPostgresSaver
        from psycopg.rows import dict_row
        from psycopg_pool import AsyncConnectionPool

        pool = AsyncConnectionPool(
            conninfo=dsn,
            min_size=1,
            max_size=int(os.environ.get("CHECKPOINT_POOL_SIZE", "5")),
            open=False,
            kwargs={
                "autocommit": True,
                "prepare_threshold": 0,
                "row_factory": dict_row,
            },
        )
        await pool.open(wait=True, timeout=10)
        try:
            saver = AsyncPostgresSaver(pool)
            await saver.setup()
        except Exception:
            await pool.close()
            raise
        _pool = pool
    else:
        if os.environ.get("APP_ENV", "dev").strip().lower() == "production":
            raise RuntimeError(
                "CHECKPOINT_DB_URL is required when APP_ENV=production "
                "(独立的 Postgres checkpoint 数据库)"
            )
        log.warning(
            "CHECKPOINT_DB_URL 未配置：使用 InMemorySaver（仅进程内，重启丢失；生产必须配置 Postgres）"
        )
        saver = InMemorySaver()

    try:
        # qwen 兼容模式支持 function calling；若 DashScope 不支持 json_schema 方式，用 function_calling。
        parser_llm = llm.with_structured_output(Intent, method="function_calling")
        planner_llm = llm.with_structured_output(Plan, method="function_calling")
        route_llm = llm.with_structured_output(AgentRouteResult, method="function_calling")
        approval_tools = _approval_tools_from_env()
        _router = IntentRouter(classifier_llm=route_llm)
        supervisor_router = IntentRouter(
            classifier_llm=route_llm, example_index=_router.example_index,
            supervisor_llm=llm.with_structured_output(SupervisorRouteResult, method="function_calling"),
            approval_tools=approval_tools,
        )

        _checkpointer = saver
        from app.semantic_memory import default_memory_store
        # 第二阶段：每个 Agent 独立编译子图，独立 checkpoint thread；公共 profile 抽取仍在 parser 中
        agent_graphs = {}
        for cfg in ALL_AGENTS:
            agent_parser_llm = llm.with_structured_output(
                build_agent_parse_model(cfg.agent_id), method="function_calling")
            agent_graphs[cfg.agent_id] = build_graph(
                parser_llm=agent_parser_llm,
                planner_llm=planner_llm,
                responder_llm=llm,
                focus_store=default_focus_store,
                memory_store=default_memory_store,
                fixed_agent=cfg.agent_id,
                approval_tools=approval_tools,
                checkpointer=saver,
            )
        clarify_graph = build_clarify_graph(
            focus_store=default_focus_store,
            memory_store=default_memory_store,
        )
        _agent_graphs = agent_graphs
        _dispatcher = AgentDispatcher(
            router=supervisor_router,
            agent_graphs=agent_graphs,
            clarify_graph=clarify_graph,
            approval_tools=approval_tools,
            list_coordinator=build_dag_coordinator(
                focus_store=default_focus_store, memory_store=default_memory_store,
                approval_tools=approval_tools),
        )
        # 兼容旧 get_graph()/测试入口：保留第一阶段统一图（生产流式路径已使用 _dispatcher）
        _graph = build_graph(
            parser_llm=parser_llm,
            planner_llm=planner_llm,
            responder_llm=llm,
            focus_store=default_focus_store,
            memory_store=default_memory_store,
            router=_router,
            approval_tools=approval_tools,
            checkpointer=saver,
        )
    except Exception:
        if _pool is not None:
            await _pool.close()
            _pool = None
        _checkpointer = None
        _graph = None
        _router = None
        _dispatcher = None
        _agent_graphs = None
        raise

    log.info(
        "graph1 runtime initialized checkpointer=%s approval_tools=%s",
        type(saver).__name__,
        sorted(approval_tools),
    )
    return _graph


def get_router():
    return _router


def get_dispatcher():
    if _dispatcher is None:
        raise RuntimeError("graph1 dispatcher 尚未初始化；请在 FastAPI lifespan 中调用 init_runtime()")
    return _dispatcher


def get_graph():
    if _graph is None:
        raise RuntimeError("graph1 runtime 尚未初始化；请在 FastAPI lifespan 中调用 init_runtime()")
    return _graph


def get_checkpointer():
    return _checkpointer


async def shutdown_runtime() -> None:
    """FastAPI lifespan 退出时关闭连接池。"""
    global _graph, _checkpointer, _pool, _router, _dispatcher, _agent_graphs
    _graph = None
    _checkpointer = None
    _router = None
    _dispatcher = None
    _agent_graphs = None
    if _pool is not None:
        await _pool.close()
        _pool = None


async def prepare_run(
    agent_obj,
    *,
    messages: list,
    user_message: str,
    conversation_id: int | None,
):
    """根据 checkpoint 状态决定本次输入：

    1. 会话 thread 有挂起 interrupt → Command(resume=用户消息)，恢复审批节点；
    2. 会话 thread 已有图状态 → 只追加本轮用户消息（历史已在 checkpoint，避免与 DB 历史重复）；
    3. 新 thread / 旧 FakeAgent（无 aget_state）→ 用 DB 历史 + 本轮用户消息作为完整输入。
    """
    config = thread_config(conversation_id)
    full_input = {"messages": messages}

    if not hasattr(agent_obj, "aget_state"):
        return full_input, config
    try:
        snapshot = await agent_obj.aget_state(config)
    except Exception as e:
        # 没有 checkpointer 或读取失败时退回“每轮完整历史”的旧行为，不阻塞本轮
        log.warning("读取 checkpoint 失败，按新 thread 处理：%r", e)
        return full_input, config

    interrupts = getattr(snapshot, "interrupts", None) if snapshot is not None else None
    if interrupts:
        return Command(resume=user_message), config

    values = getattr(snapshot, "values", None) if snapshot is not None else None
    if isinstance(values, dict) and values.get("messages"):
        return {"messages": [("user", user_message)]}, config

    return full_input, config
