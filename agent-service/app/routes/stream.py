# -*- coding: utf-8 -*-
"""SSE 流式对话端点：POST /agent/chat/stream（Java 网关调用，鉴权同 /agent/chat）。

事件协议（id 递增，空行分隔）：
    start  {conversation_id}
    tool      {name}             工具开始执行（前端显示查询进度）
    progress  {stage}            回复正在生成或校验
    done      {content, status}  最终校验后的正文或兜底文案
    error     {message}          异常（流已开始，只能用事件表达）

模型产生的正文只在图完成校验后通过 done 一次性发送，避免金额、售后资格或操作结果
在校验前被用户看到。所有模型正文统一遵守该规则，进度和心跳仍实时推送。
旧图保留原有商品溯源校验与 tool_miss 告警逻辑，同样只在校验结束后发送正文。
整轮预算 TURN_BUDGET_S 内保持 15s 心跳，超时仅发 error 帧，由 Java 落库兜底。

可测试性：`sse_events()` 接受注入的 agent/redis，纯逻辑单测不需要 key 和网络。
"""
import asyncio
import json
from contextlib import suppress
from time import monotonic
from typing import AsyncIterator

from langchain_core.messages import AIMessage, AIMessageChunk
from fastapi import APIRouter, Depends
from fastapi.responses import StreamingResponse

from app import observability, turn_budget
from app.DTO.chat_request import chat_request
from app.context import user_id_var
from app.get_history import fetch_history
from app.graph1 import runtime as graph_runtime
from app.graph1.failure_code import fallback_message, failure_code_from_violations
from app.http_client import get_client
from app.logging import log
from app.redis_client import get_redis
from app.routes.auth import verify_internal_token
from app.routes.chat import BUYING_HINTS, FABRICATION_FALLBACK
from app.save_focus import derive_focus, fabrication_problems, retry_reason, save_focus
from app.semantic_memory import search_user_memories
from app.tools import fetch_user_profile_snapshot

stream_router = APIRouter(
    prefix="/agent",
    dependencies=[Depends(verify_internal_token)],
)

# 测试可注入 fake agent；生产为 None，chat_stream 会从 graph1.runtime 取已初始化的编译图
agent = None

HEARTBEAT_S = 15.0       # 心跳间隔：必须小于所有代理的空闲超时
# 单轮上限 = 整轮预算（TURN_BUDGET_S，默认 45s，必须小于 Java 同步 readTimeout=60s）；
# 保留 MAX_STREAM_S 这个名字兼容旧引用。整轮从请求进入开始算（含取焦点/历史）。
MAX_STREAM_S = turn_budget.TURN_BUDGET_S

SSE_HEADERS = {
    "Cache-Control": "no-cache, no-transform",   # no-transform：别让中间层压缩/改写
    "Connection": "keep-alive",
    "X-Accel-Buffering": "no",                   # Nginx 不缓冲
}


class Ids:
    """SSE 的 id 字段：递增，为将来断线续传留游标。"""

    def __init__(self) -> None:
        self._n = 0

    def next(self) -> int:
        self._n += 1
        return self._n


def frame(event: str, data: dict, eid: int | None = None) -> str:
    """编码一帧 SSE。data 用 JSON（ensure_ascii=False），json 里不会有裸换行。"""
    lines = []
    if eid is not None:
        lines.append(f"id: {eid}")
    lines.append(f"event: {event}")
    lines.append(f"data: {json.dumps(data, ensure_ascii=False)}")
    return "\n".join(lines) + "\n\n"


def text_of(chunk) -> str:
    """从消息块里取文本；兼容 content 是字符串或 block 列表两种形态。"""
    content = getattr(chunk, "content", "")
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        return "".join(
            str(b.get("text", "")) if isinstance(b, dict) else str(b) for b in content
        )
    return ""


def _tool_names(chunk) -> list[tuple[str, str]]:
    """从消息块里取"模型开始调用的工具"：[(call_id, name)]，只返回带名字的块。"""
    out = []
    for tc in getattr(chunk, "tool_call_chunks", None) or []:
        if isinstance(tc, dict):
            name, cid = tc.get("name"), tc.get("id")
        else:
            name, cid = getattr(tc, "name", None), getattr(tc, "id", None)
        if name:
            out.append((str(cid or name), str(name)))
    return out


async def sse_events(
    *,
    agent_obj,
    messages: list,
    focus: dict | None,
    redis,
    key: str,
    turn_id: int | None,
    user_message: str,
    conversation_id: int | None,
    user_id: int | None = None,
    profile: dict | None = None,
    memories: list | None = None,
    heartbeat_s: float = HEARTBEAT_S,
    max_seconds: float | None = None,
) -> AsyncIterator[str]:
    """把 agent 的流式输出转成 SSE 帧。agent_obj/redis 注入，便于单测。

    max_seconds 为 None 时用整轮预算 TURN_BUDGET_S；chat_stream 会传入扣除入口耗时后的剩余值。
    """
    if max_seconds is None:
        max_seconds = turn_budget.TURN_BUDGET_S
    if user_id is not None:
        user_id_var.set(user_id)      # 工具在别的线程/任务里读这个上下文变量

    ids = Ids()
    # 绝对截止时间必须在任何路由/checkpoint 读取之前建立：意图路由、checkpoint、
    # LLM、工具、最终校验共用同一份预算，不能在 resolve_run 之后才计时。
    deadline = monotonic() + max(0.01, max_seconds)
    yield frame("start", {"conversation_id": conversation_id}, ids.next())

    # 第二阶段：生产 AgentDispatcher 负责按 Agent 选择独立 checkpoint thread；
    # 兼容旧 FakeAgent/旧单图（无 resolve_run）仍走 prepare_run。
    run_agent = agent_obj
    extra_context: dict = {}
    try:
        remaining = max(0.01, deadline - monotonic())
        if hasattr(agent_obj, "resolve_run"):
            plan = await asyncio.wait_for(
                agent_obj.resolve_run(
                    messages=messages,
                    user_message=user_message,
                    conversation_id=conversation_id,
                    focus=focus,
                    profile=profile,
                    memories=memories,
                    deadline=deadline,
                ),
                timeout=remaining,
            )
            run_agent = plan.graph
            run_input, run_config = plan.run_input, plan.run_config
            extra_context = dict(plan.context or {})
        else:
            # 会话级 thread + checkpointer：挂起的 HITL 用 Command(resume=...) 恢复；
            # 已有图状态的普通新一轮只追加新用户消息，避免和 DB 历史重复。
            run_input, run_config = await asyncio.wait_for(
                graph_runtime.prepare_run(
                    agent_obj,
                    messages=messages,
                    user_message=user_message,
                    conversation_id=conversation_id,
                ),
                timeout=remaining,
            )
    except Exception as e:
        timed_out = turn_budget.is_timeout_error(e) or monotonic() >= deadline
        log.error("stream 路由/checkpoint 失败 cid=%s timed_out=%s err=%r",
                  conversation_id, timed_out, e)
        code = "timeout" if timed_out else "internal_error"
        observability.record_fallback(goal="unknown", failure_code=code, stage="stream_resolve")
        observability.record_turn(goal="unknown", status="FAILED", failure_code=code)
        yield frame("error", {
            "message": turn_budget.TURN_TIMEOUT_FALLBACK if timed_out else "回答中断，请重试"
        }, ids.next())
        return

    # 队列做解耦：pump 负责消费 agent 流，主循环负责心跳和断流；有界队列天然背压
    queue: asyncio.Queue = asyncio.Queue(maxsize=256)
    state: dict = {"messages": []}
    final_state: dict = {}
    parts: list[str] = []
    seen_tools: set[str] = set()

    async def pump() -> None:
        try:
            run_context = {
                "focus": focus,
                "profile": profile,
                "memories": memories,
                "user_id": user_id,
                "turn_id": turn_id,
                "conversation_id": conversation_id,
                "deadline": deadline,
            }
            run_context.update(extra_context)
            async for mode, payload in run_agent.astream(
                run_input,
                stream_mode=["messages", "values", "custom"],
                context=run_context,
                config=run_config,
            ):
                await queue.put((mode, payload))
        except Exception as e:                     # 异常交给主循环，用 error 帧表达
            await queue.put(("__error__", e))
        else:
            await queue.put(None)

    task = asyncio.create_task(pump())
    try:
        while True:
            now = monotonic()
            if now >= deadline:
                log.error("stream 整轮预算耗尽 cid=%s budget=%.1fs", conversation_id, max_seconds)
                observability.record_fallback(goal="unknown", failure_code="timeout", stage="stream_timeout")
                observability.record_turn(goal="unknown", status="FAILED", failure_code="timeout")
                yield frame("error", {"message": turn_budget.TURN_TIMEOUT_FALLBACK}, ids.next())
                return
            # 等待时间不能超过剩余预算，否则模型静默时最坏会晚一个心跳间隔才报超时
            wait_s = min(heartbeat_s, max(0.01, deadline - now))
            try:
                item = await asyncio.wait_for(queue.get(), timeout=wait_s)
            except asyncio.TimeoutError:
                if monotonic() >= deadline:
                    log.error("stream 整轮预算耗尽 cid=%s budget=%.1fs", conversation_id, max_seconds)
                    observability.record_fallback(goal="unknown", failure_code="timeout", stage="stream_timeout")
                    observability.record_turn(goal="unknown", status="FAILED", failure_code="timeout")
                    yield frame("error", {"message": turn_budget.TURN_TIMEOUT_FALLBACK}, ids.next())
                    return
                yield ": ping\n\n"               # 注释帧：只保活，前端忽略
                continue
            if item is None:
                break

            mode, payload = item
            if mode == "__error__":
                raise payload

            if mode == "custom":
                if isinstance(payload, dict) and payload.get("type") == "tool_start":
                    tool_payload = {"name": payload["name"]}
                    if payload.get("task_id"):
                        tool_payload.update(task_id=payload["task_id"], agent=payload["agent"])
                    if payload.get("action_id"):
                        tool_payload["action_id"] = payload["action_id"]
                    yield frame("tool", tool_payload, ids.next())
                elif isinstance(payload, dict) and payload.get("type") == "answer_progress":
                    yield frame("progress", {"stage": payload["stage"]}, ids.next())
            elif mode == "messages":
                chunk, meta = payload
                # 模型 chunk 仅在兼容旧图时用于结尾聚合；内部分段与工具结果不对外发送。
                node_name = (meta or {}).get("langgraph_node") if isinstance(meta, dict) else None
                if node_name not in (None, "responder"):
                    continue
                # 完整 AIMessage 和 ToolMessage 由 values 提供，避免重复聚合。
                if not isinstance(chunk, AIMessageChunk):
                    continue
                for cid, name in _tool_names(chunk):
                    if cid in seen_tools:
                        continue
                    seen_tools.add(cid)
                    yield frame("tool", {"name": name}, ids.next())
                text = text_of(chunk)
                if text:
                    parts.append(text)
            elif mode == "values":
                # 每步全量 state；最后一条就是完整 messages，以及 final_status/failure_code
                if isinstance(payload, dict):
                    final_state = payload
                state["messages"] = (payload or {}).get("messages") or state["messages"]
    except Exception as e:
        # 流已经开始（200 已发出），异常只能变成 error 帧；绝不能 raise 出去，
        # 否则 Starlette 直接关连接，前端只看到"断线"却拿不到原因
        log.error("stream 失败 cid=%s timeout=%s err=%r",
                  conversation_id, turn_budget.is_timeout_error(e), e)
        timed_out = turn_budget.is_timeout_error(e)
        code = "timeout" if timed_out else "internal_error"
        observability.record_fallback(goal="unknown", failure_code=code, stage="stream_error")
        observability.record_turn(goal="unknown", status="FAILED", failure_code=code)
        msg = (turn_budget.TURN_TIMEOUT_FALLBACK if timed_out else "回答中断，请重试")
        yield frame("error", {"message": msg}, ids.next())
        return
    finally:
        task.cancel()
        with suppress(asyncio.CancelledError):
            await task

    final_text = "".join(parts)

    # graph1 的正文只能来自最终 AIMessage；绝不在缺失终态或正文时回退到未校验的 chunks。
    if "final_status" in final_state or "phase" in final_state or hasattr(agent_obj, "resolve_run"):
        state_messages = final_state.get("messages") or []
        last = state_messages[-1] if state_messages else None
        content = text_of(last).strip() if isinstance(last, AIMessage) and not last.tool_calls else ""
        status = final_state.get("final_status")
        phase = final_state.get("phase")
        approval = final_state.get("approval")
        awaiting = status == "AWAITING" and isinstance(approval, dict) and approval.get("status") == "pending"
        # 审批中断是合法的等待终态；其他生产终态必须经过 finalize。
        complete = phase == "done" or (awaiting and phase in ("awaiting_approval", "awaiting_action_approval"))
        if not complete or not content or (status not in ("SENT", "FAILED", "CLARIFIED", "CANCELLED") and not awaiting):
            yield frame("done", {"content": turn_budget.AGENT_ERROR_FALLBACK, "status": "FAILED"}, ids.next())
            return
        if status == "FAILED" or final_state.get("failure_code") or final_state.get("answer_violations"):
            code = final_state.get("failure_code") or failure_code_from_violations(final_state.get("answer_violations"))
            goal = (final_state.get("intent") or {}).get("goal")
            # 失败时从统一失败码映射生成固定文案，避免错误终态携带草稿。
            yield frame("done", {"content": fallback_message(code, goal=goal), "status": "FAILED"}, ids.next())
            return
        write_result = final_state.get("write_result")
        done_payload = {"content": content, "status": "SENT"}
        # Tier B：写动作待用户确认 → 独立 approval 事件 + done.approval；前端渲染“确认执行/取消”卡片。
        # 注意此轮不发送 ui_action，避免前端再渲染“打开业务界面”按钮。
        if (isinstance(approval, dict) and approval.get("kind") == "action_write"
                and approval.get("status") == "pending"):
            yield frame("approval", approval, ids.next())
            done_payload["approval"] = approval
            yield frame("done", done_payload, ids.next())
            return
        # 已确认/已取消的审批结果：通知前端更新原审批卡片状态；Java 也会把旧消息 extra.approval 更新为终态。
        if (isinstance(approval, dict) and approval.get("kind") == "action_write"
                and approval.get("status") in ("approved", "rejected")):
            resolution = {
                "id": approval.get("id"),
                "status": approval.get("status"),
                "decision": approval.get("decision"),
                "action": approval.get("action"),
                "action_id": approval.get("action_id"),
            }
            yield frame("approval_resolved", resolution, ids.next())
            done_payload["approval_resolution"] = resolution
        # 只读证据门禁后的 UI 操作入口（前端只展示卡片，用户点击后自行在业务界面最终确认）
        ui_action = final_state.get("ui_action")
        if ui_action:
            done_payload["ui_action"] = ui_action
        if isinstance(write_result, dict):
            done_payload["write_result"] = {
                "ok": bool(write_result.get("ok")),
                "action": write_result.get("action"),
                "summary": write_result.get("summary"),
                "uncertain": bool(write_result.get("uncertain")),
                "error_code": write_result.get("error_code"),
            }
        yield frame("done", done_payload, ids.next())
        return

    # 兼容旧 agent_obj（values 里没有 final_status）的回滚/测试路径：保留旧校验与焦点保存逻辑。
    final_messages = state["messages"] or [AIMessage(content=final_text)]
    last = final_messages[-1]
    if not isinstance(last, AIMessage) or last.tool_calls or not text_of(last).strip():
        yield frame("done", {"content": turn_budget.AGENT_ERROR_FALLBACK, "status": "FAILED"}, ids.next())
        return
    final_text = text_of(last)
    response = {"messages": final_messages}

    # 先校验实际将要展示的完整文本。引用焦点/历史中已展示商品仍属于合法回答。
    problems = fabrication_problems(response, focus)
    if problems:
        log.error("stream 编造拦截 cid=%s problems=%s reply=%r",
                  conversation_id, problems, final_text[:120])
        observability.record_fallback(goal="unknown", failure_code="fabrication", stage="stream_fabrication")
        observability.record_turn(goal="unknown", status="FAILED", failure_code="fabrication", legacy=True)
        yield frame("done", {"content": FABRICATION_FALLBACK, "status": "FAILED"}, ids.next())
        return

    buying = any(k in user_message for k in BUYING_HINTS)
    if retry_reason(response, buying, focus) == "tool_miss":
        observability.record_retry(route="stream", reason="tool_miss")
        log.warning("stream tool_miss cid=%s msg=%s", conversation_id, user_message[:40])

    # 焦点在 done 之前落盘：客户端收到 done 就会关连接，之后再写就没机会了
    try:
        new_focus = derive_focus(focus, final_messages, turn_id)
        if not await save_focus(redis, key, new_focus):
            log.warning("focus 未落盘 cid=%s turn=%s", conversation_id, turn_id)
    except Exception as e:                        # 焦点失败不影响已经生成的回复
        log.error("stream 焦点写入异常 cid=%s err=%r", conversation_id, e)

    observability.record_turn(goal="unknown", status="SENT", legacy=True)
    yield frame("done", {"content": final_text, "status": "SENT"}, ids.next())


@stream_router.post("/chat/stream")
async def chat_stream(req: chat_request) -> StreamingResponse:
    """SSE 入口。历史与焦点在流开始前取（失败可以正常返回 HTTP 错误）。"""
    started = monotonic()                         # 整轮预算从请求进入开始算（含取焦点/历史）
    user_id_var.set(req.user_id)
    key = f"focus:{{{req.conversation_id}}}"

    redis = await get_redis()
    focus = None
    try:
        payload = await redis.get(key)
        focus = json.loads(payload) if payload else None
    except Exception as e:                        # 焦点坏了不该挡住整轮对话
        log.warning("stream 读焦点失败，按无焦点继续：%r", e)

    hist = await fetch_history(get_client(), req.conversation_id, req.currentMessage_id, req.user_id)
    if hist.degraded:
        log.warning("ctx degraded", extra={"cid": req.conversation_id, "state": hist.state,
                                           "detail": hist.detail})
    profile = None
    memories = []
    if req.user_id is not None:
        async def _load_personal_context():
            # 画像与语义记忆并发加载，短超时；任一侧失败都按无该上下文继续
            p_res, m_res = await asyncio.gather(
                fetch_user_profile_snapshot(timeout=0.5),
                search_user_memories(req.message, timeout=0.5),
                return_exceptions=True,
            )
            p_val = None if isinstance(p_res, Exception) else p_res
            m_val = [] if isinstance(m_res, Exception) else (m_res or [])
            return p_val, m_val
        try:
            profile, memories = await _load_personal_context()
        except Exception as e:
            log.warning("加载用户画像/语义记忆失败，按无上下文继续 cid=%s err=%r", req.conversation_id, e)
    messages = hist.messages + [("user", req.message)]
    budget_left = turn_budget.TURN_BUDGET_S - (monotonic() - started)
    agent_obj = agent if agent is not None else graph_runtime.get_dispatcher()

    return StreamingResponse(
        sse_events(
            agent_obj=agent_obj,
            messages=messages,
            focus=focus,
            redis=redis,
            key=key,
            turn_id=req.currentMessage_id,
            user_message=req.message,
            conversation_id=req.conversation_id,
            user_id=req.user_id,
            profile=profile,
            memories=memories,
            max_seconds=max(0.1, budget_left),
        ),
        media_type="text/event-stream",
        headers=SSE_HEADERS,
    )
