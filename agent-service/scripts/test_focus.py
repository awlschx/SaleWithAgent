# -*- coding: utf-8 -*-
"""focus 改版自检：只记用户可见的 id + 并行多路合并 + 并发写入 CAS。

    python scripts/test_focus.py

纯逻辑用例不依赖 Redis / Milvus / 网络；CAS 用例在本机 Redis 未启动时自动跳过。
"""
import asyncio
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from langchain_core.messages import AIMessage, HumanMessage, ToolMessage  # noqa: E402

from app.save_focus import derive_focus, is_fabricated, save_focus  # noqa: E402


def tool_call(calls):
    """一条带 tool_calls 的 AI 消息（并行调用就是一条消息里多个 call）。"""
    return AIMessage(content="", tool_calls=[
        {"name": name, "args": args, "id": cid} for name, args, cid in calls
    ])


def tool_result(name, content, cid, status="success"):
    return ToolMessage(content=content, tool_call_id=cid, name=name, status=status)


def product_lines(ids, price=1.0):
    return "\n".join(f"{i}｜商品{i}｜{price + i}元" for i in ids)


def base_old(cid=1, item_id=900):
    return {"current": {"items": [{"id": item_id, "name": "旧商品", "price": 1.0}], "turn_id": cid},
            "last_turn_id": cid}


def check_only_shown():
    """工具返回 20 条，回复只列 5 条 → focus 只记 5 条，且顺序与回复一致。"""
    msgs = [
        HumanMessage("300 以内的耳机"),
        tool_call([("search_products", {"query": "耳机"}, "c1")]),
        tool_result("search_products", "检索方向：耳机\n" + product_lines(range(1, 21)), "c1"),
        AIMessage("为你找到 20 件相关商品，价格 2–21 元，先看这 5 件：\n"
                  + "\n".join(f"{i}｜商品{i}｜{i + 1}元" for i in (7, 3, 5, 9, 11))
                  + "\n有预算偏好吗？"),
    ]
    focus = derive_focus(base_old(), msgs, 2)
    ids = [it["id"] for it in focus["current"]["items"]]
    assert ids == [7, 3, 5, 9, 11], ids          # 只记展示的 5 条，且按展示顺序
    assert focus["prev"]["items"][0]["id"] == 900
    print("OK 只记展示给用户的 id")


def check_parallel_merge():
    """一条消息发 3 路并行检索，回复按 3 组分列 → current 合并，prev 只轮转一次。"""
    msgs = [
        HumanMessage("送女朋友的礼物"),
        tool_call([("search_products", {"query": "香水"}, "a"),
                   ("search_products", {"query": "项链"}, "b"),
                   ("search_products", {"query": "口红"}, "c")]),
        tool_result("search_products", "检索方向：香水\n101｜香水A｜299元\n102｜香水B｜399元", "a"),
        tool_result("search_products", "检索方向：项链\n201｜项链A｜599元\n202｜项链B｜699元", "b"),
        tool_result("search_products", "检索方向：口红\n301｜口红A｜199元\n301｜口红A｜199元", "c"),
        AIMessage("三路都找到了一些：\n"
                  "101｜香水A｜299元\n102｜香水B｜399元\n"
                  "201｜项链A｜599元\n202｜项链B｜699元\n"
                  "301｜口红A｜199元"),
    ]
    focus = derive_focus(base_old(), msgs, 2)
    ids = [it["id"] for it in focus["current"]["items"]]
    assert ids == [101, 102, 201, 202, 301], ids       # 三路合并 + 去重
    assert focus["prev"]["items"][0]["id"] == 900     # prev 是上一轮，不是上一个工具
    print("OK 并行多路合并，prev 一轮只轮转一次")


def check_format_slip():
    """回复少了价格（只写 id｜名称）也要认出来。"""
    msgs = [
        HumanMessage("纯棉T恤"),
        tool_call([("search_products", {"query": "T恤"}, "c1")]),
        tool_result("search_products", "123｜纯棉宽松短袖T恤｜49元", "c1"),
        AIMessage("推荐这款：123｜纯棉宽松短袖T恤"),
    ]
    focus = derive_focus(None, msgs, 1)
    assert [it["id"] for it in focus["current"]["items"]] == [123], focus
    print("OK 格式写残时仍能认出 id｜名称")


def check_no_items_keeps_old():
    """有检索但回复没列商品（如"暂无合适商品"）→ 不覆盖上一轮展示。"""
    old = base_old()
    msgs = [
        HumanMessage("有没有落地台灯"),
        tool_call([("search_products", {"query": "落地台灯"}, "c1")]),
        tool_result("search_products", "检索方向：落地台灯\n1｜台灯｜99元", "c1"),
        AIMessage("该方向暂无合适商品，需要我换个品类看看吗？"),
    ]
    focus = derive_focus(old, msgs, 2)
    assert focus["current"] == old["current"], focus["current"]
    assert focus.get("prev") is None, "没展示新商品就不该轮转 prev"
    assert focus["last_turn_id"] == 2
    print("OK 无展示时保留旧 current")


def check_hallucinated_dropped():
    """回复里编的 id 不在工具结果里 → 不记。"""
    msgs = [
        HumanMessage("耳机"),
        tool_call([("search_products", {"query": "耳机"}, "c1")]),
        tool_result("search_products", "5｜真耳机｜199元", "c1"),
        AIMessage("推荐：\n999｜不存在的耳机｜1元"),
    ]
    focus = derive_focus(base_old(), msgs, 2)
    assert focus["current"]["items"][0]["id"] == 900, focus["current"]
    print("OK 回复里编造的 id 不记")


def check_last_mentioned():
    """只有用户见过的 id 才能成为 last_mentioned_id。"""
    old = base_old(cid=1, item_id=5)
    seen = [
        HumanMessage("这款评价怎么样"),
        tool_call([("get_review_summary", {"product_id": 5}, "r1")]),
        tool_result("get_review_summary", "评价：分数 4.8", "r1"),
        AIMessage("这款评价不错，平均 4.8 分。"),
    ]
    focus = derive_focus(old, seen, 2)
    assert focus["last_mentioned_id"] == 5, focus

    unseen = [
        HumanMessage("这个呢"),
        tool_call([("get_review_summary", {"product_id": 777}, "r2")]),
        tool_result("get_review_summary", "商品 id=777 不在当前会话的候选商品里。", "r2"),
        AIMessage("这个 id 我确认不了。"),
    ]
    focus = derive_focus(base_old(cid=1, item_id=5), unseen, 2)
    assert "last_mentioned_id" not in focus, focus
    print("OK last_mentioned 只接受见过的 id")


def check_idempotent_and_none():
    msgs = [HumanMessage("耳机"),
            tool_call([("search_products", {"query": "耳机"}, "c1")]),
            tool_result("search_products", "5｜真耳机｜199元", "c1"),
            AIMessage("5｜真耳机｜199元")]
    first = derive_focus(None, msgs, 7)                  # old=None 不炸
    assert first["current"]["items"][0]["id"] == 5
    again = derive_focus(first, msgs, 7)                 # 同 turn 幂等
    assert again is first
    print("OK 幂等 + old=None")


def check_fabricated():
    msgs = [HumanMessage("300 以内的耳机"), AIMessage("10876｜纯棉T恤｜49元")]
    assert is_fabricated({"messages": msgs}) is True
    print("OK no_tool 编造仍能识别")


async def check_save_never_raises():
    """Redis 整体不可用时，焦点写失败不能把整轮回复变成 500。"""
    class BrokenRedis:
        async def eval(self, *a, **kw):
            raise ConnectionError("redis down")

        async def set(self, *a, **kw):
            raise ConnectionError("redis down")

    ok = await save_focus(BrokenRedis(), "k", {"last_turn_id": 1})
    assert ok is False, ok
    print("OK Redis 全挂时 save_focus 不抛、返回 False")


async def check_cas():
    """CAS：旧轮次不能覆盖新轮次。本机 Redis 没起就跳过。"""
    from redis.asyncio import Redis

    r = Redis.from_url("redis://127.0.0.1:6379/0", decode_responses=True,
                       socket_connect_timeout=0.3, socket_timeout=0.3)
    try:
        await r.ping()
    except Exception:
        print("SKIP CAS：本机 Redis 未启动，脚本逻辑待联调（代码路径已覆盖降级分支）")
        await r.aclose()
        return

    key = "test:focus:cas"
    await r.delete(key)
    ok_new = await save_focus(r, key, {"last_turn_id": 10, "current": {"items": [{"id": 1}]}})
    ok_stale = await save_focus(r, key, {"last_turn_id": 9, "current": {"items": [{"id": 2}]}})
    stored = json.loads(await r.get(key))
    assert ok_new is True and ok_stale is False, (ok_new, ok_stale)
    assert stored["current"]["items"][0]["id"] == 1, stored
    ok_next = await save_focus(r, key, {"last_turn_id": 11, "current": {"items": [{"id": 3}]}})
    assert ok_next is True
    await r.delete(key)
    await r.aclose()
    print("OK CAS：旧轮次写入被拒，新轮次可覆盖")


if __name__ == "__main__":
    for fn in (check_only_shown, check_parallel_merge, check_format_slip,
               check_no_items_keeps_old, check_hallucinated_dropped,
               check_last_mentioned, check_idempotent_and_none, check_fabricated):
        fn()
    asyncio.run(check_save_never_raises())
    asyncio.run(check_cas())
    print("focus 自检全部通过")
