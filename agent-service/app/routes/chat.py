import asyncio
import os

import httpx
import json
from fastapi import APIRouter, Depends, HTTPException, Request

from app import observability, turn_budget
from app.DTO.chat_request import chat_request
from app.VO.chat_response import chat_response
from app.context import user_id_var
from app.get_focus import focus_current, focus_prev, focus_last_id, focus_last_in
from app.get_history import fetch_history
from app.graph import agent
from app.http_client import get_client
from app.logging import log
from app.prompts.system import PROMPT_VER
from app.redis_client import get_redis
from app.routes.auth import verify_internal_token
from app.save_focus import derive_focus, fabrication_problems, turn_tool_results, save_focus, retry_reason

chat_router = APIRouter(
    prefix="/agent",
    dependencies=[Depends(verify_internal_token)],
)
JAVA_BASE_URL = os.environ.get("JAVA_BASE_URL", "")
INTERNAL_TOKEN = os.environ.get("INTERNAL_TOKEN", "")


FABRICATION_FALLBACK = "商品检索暂时异常，请稍后再试。"
# 重试时追加的一轮用户话术：把"工具纪律"在出错点再钉一遍（system 里的规则模型会飘）
RETRY_NUDGE = (
    "[系统提示] 你刚才没有调用任何商品工具就作答了。你看不到商品库，只能通过工具取数据："
    "新需求调用 search_products（抽象需求也要翻译成 2–3 个具体商品方向再搜）；"
    "问已展示或提及的商品调用 get_product_detail 或 get_review_summary。"
    "禁止凭记忆或历史对话列出商品 id、价格、销量、库存、详情页标注。"
)
# 命中这些词就认为用户是在提购买/检索需求：本轮却没调工具，说明模型在凭空作答
BUYING_HINTS = ("买", "购", "推荐", "找", "想要", "多少钱", "价格", "预算", "有没有", "来一")
def _legacy_failed_response(content: str, *, failure_code: str, stage: str):
    """旧非流式链路（/agent/chat）的失败轮次也进入 fallback/turn 指标。"""
    observability.record_fallback(goal="unknown", failure_code=failure_code, stage=stage)
    observability.record_turn(goal="unknown", status="FAILED", failure_code=failure_code, legacy=True)
    return chat_response(content=content, status="FAILED")


async def _invoke_agent(messages, focus, deadline: float):
    """在整轮剩余预算内调用 agent；超时/耗尽的异常由调用方转成失败文案。"""
    left = turn_budget.remaining(deadline)
    if left <= 0:
        raise TimeoutError("turn budget exhausted")
    return await asyncio.wait_for(
        agent.ainvoke({"messages": messages}, context={"focus": focus}),
        timeout=left,
    )


@chat_router.post("/chat")
async def chat(req: chat_request) -> chat_response:
    deadline = turn_budget.new_deadline()      # 整轮预算从请求进入开始算（含取焦点/上下文）
    message = req.message
    conversation_id = req.conversation_id
    current_message_id = req.currentMessage_id
    user_id = req.user_id

    user_id_var.set(user_id)
    print(conversation_id, user_id)

    #拿到redis
    redis =await get_redis()
    #获取焦点、
    #焦点按会话隔离：写死一个 key 会让所有用户共用同一份焦点
    key = f"focus:{{{conversation_id}}}"
    # current_focus = focus_current(key)
    #
    # prev_focus = focus_prev(key)
    #
    # last_id_focus = focus_last_id(key)
    #
    # last_in_focus = focus_last_in(key)
    payload =await redis.get(key)
    focus:dict|None = json.loads(payload) if payload else None
    #获取上下文
    client:httpx.AsyncClient = get_client()
    # context_result = await client.get(
    #     url=JAVA_BASE_URL+f"/internal/conversations/{conversation_id}/context",
    #     params={"beforeMessageId":current_message_id},
    #     headers={"X-Internal-Token": INTERNAL_TOKEN,
    #              "X-User-Id": str(user_id), },
    #
    # )
    # print("context_result:      ", context_result)
    # if context_result.status_code != 200:
    #     print("context body:", context_result.text[:500])
    #     raise HTTPException(status_code=502, detail="获取会话上下文失败")
    # history = context_result.json()["data"]["items"]
    # messages = [(m["role"],m["content"]) for m in history]
    # messages.append(("user",message))
    # print("messages:     " ,messages)
    hist = await fetch_history(client, conversation_id, current_message_id, user_id)
    if hist.degraded:
        log.warning("ctx degraded", extra={"cid": conversation_id, "state": hist.state, "detail": hist.detail})
    messages = hist.messages + [("user", message)]
    # 调 middleware 的时候要用 focus；整轮预算内调用 agent
    try:
        response = await _invoke_agent(messages, focus, deadline)
    except Exception as e:
        if turn_budget.is_timeout_error(e):
            log.error("turn 超时 cid=%s stage=first err=%r", conversation_id, e)
            return _legacy_failed_response(
                turn_budget.TURN_TIMEOUT_FALLBACK, failure_code="timeout", stage="chat_timeout",
            )
        log.error("turn agent 异常 cid=%s stage=first err=%r",
                  conversation_id, e, exc_info=True)
        return _legacy_failed_response(
            turn_budget.AGENT_ERROR_FALLBACK, failure_code="internal_error", stage="chat_error",
        )

    # 本轮到底调没调工具：没工具却给了商品数据（fabricated），或购买意图零工具（tool_miss），都要重试一次
    tool_names = [n for n, _, _ in turn_tool_results(response["messages"])]
    log.info("turn cid=%s tools=%s prompt_ver=%s", conversation_id, tool_names, PROMPT_VER)

    buying = any(k in message for k in BUYING_HINTS)
    reason = retry_reason(response, buying, focus)
    if reason:
        observability.record_retry(route="chat", reason=reason)
        log.warning("retry cid=%s reason=%s msg=%s reply=%r",
                    conversation_id, reason, message[:40],
                    str(response["messages"][-1].content)[:120])
        try:
            retried = await _invoke_agent(messages + [("user", RETRY_NUDGE)], focus, deadline)
        except Exception as e:
            if reason == "tool_miss" and turn_budget.is_timeout_error(e):
                # 首轮只是没调工具但内容有出处（无编造），重试超时则回退首轮合法回答
                log.warning("retry 超时，回退首轮合法回答 cid=%s err=%r", conversation_id, e)
            elif reason == "tool_miss":
                log.warning("retry 异常，回退首轮合法回答 cid=%s err=%r", conversation_id, e)
            else:
                timed_out = turn_budget.is_timeout_error(e)
                log.error("retry 失败 cid=%s timeout=%s err=%r",
                          conversation_id, timed_out, e, exc_info=not timed_out)
                return _legacy_failed_response(
                    (turn_budget.TURN_TIMEOUT_FALLBACK if timed_out
                     else turn_budget.AGENT_ERROR_FALLBACK),
                    failure_code=("timeout" if timed_out else "internal_error"),
                    stage="chat_retry_error",
                )
        else:
            response = retried
            problems = fabrication_problems(response, focus)
            if problems:
                # 补一次仍有对不上来源的商品数据：宁可回失败文案，也不能把编的商品发给用户；
                # 仅 tool_miss（没调工具但内容有出处，比如复述已展示商品）不再硬失败
                log.error("retry 后仍有无来源商品数据 cid=%s problems=%s", conversation_id, problems)
                return _legacy_failed_response(
                    FABRICATION_FALLBACK, failure_code="fabrication", stage="chat_retry_fabrication",
                )
    # 获取新focus：只记用户可见的 id（见 save_focus 模块头），并行多路已合并
    new_focus = derive_focus(focus, response["messages"], current_message_id)
    # 存新focus：CAS 写入，并发请求里旧轮次不能覆盖新轮次；写失败只丢焦点，不影响回复
    if not await save_focus(redis, key, new_focus):
        log.warning("focus 未落盘（被更新的轮次拒绝，或 Redis 不可用）cid=%s turn=%s",
                    conversation_id, current_message_id)


    print("response,content",response["messages"][-1].content)
    print("old_focus",focus)
    for m in response["messages"]:
        print("MSG", type(m).__name__,
              "tool_calls=", getattr(m, "tool_calls", None),
              "status=", getattr(m, "status", None),
              "tool_call_id=", getattr(m, "tool_call_id", None),
              str(m.content)[:100])
    observability.record_turn(goal="unknown", status="SENT", legacy=True)
    return chat_response(content=response["messages"][-1].content)


