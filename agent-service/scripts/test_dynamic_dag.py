"""离线回归：Supervisor -> Dispatcher -> DAG -> 已校验 SSE；不连接模型/Java。"""
import asyncio
import json
import os
import sys
from copy import deepcopy
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

from app.graph1.coordinator import build_list_coordinator
from app.graph1.dag_plan import MAX_COUPONS, validate_dag
from app.graph1.dispatcher import AgentDispatcher
from app.graph1.node import TOOL_BY_NAME
from app.graph1.router import IntentRouter
from app.routes.stream import sse_events
from test_sse import parse


QUERY = "购物车里的商品用我已有的券怎么结算最划算"
PLAN = [
    {"step_id": "cart", "agent": "account_agent", "tool": "get_cart"},
    {"step_id": "coupons", "agent": "coupon_agent", "tool": "get_my_coupons",
     "args": {"status": "ok"}},
    {"step_id": "preview", "agent": "order_agent", "tool": "preview_order",
     "depends_on": ["cart", "coupons"], "bindings": [
         {"arg": "items", "source": "cart", "select": "cart_items"},
         {"arg": "coupon_id", "source": "coupons", "select": "usable_coupon_ids"},
     ]},
]


def invalid(plan, **kwargs):
    try:
        validate_dag(plan, user_text=QUERY, **kwargs)
    except ValueError:
        return
    raise AssertionError("invalid DAG accepted")


def check_validation():
    assert len(validate_dag(PLAN, user_text=QUERY)) == 3
    bad = deepcopy(PLAN)
    bad[0]["depends_on"] = ["preview"]
    invalid(bad)
    bad = deepcopy(PLAN)
    bad[0]["step_id"] = "coupons"
    invalid(bad)
    bad = deepcopy(PLAN)
    bad[0]["agent"] = "order_agent"
    invalid(bad)
    bad = deepcopy(PLAN)
    bad[0]["tool"] = "cart_remove"
    invalid(bad)
    bad = deepcopy(PLAN)
    bad[0]["args"] = {"user_id": 100}
    invalid(bad)
    bad = deepcopy(PLAN)
    bad[2]["args"] = {"coupon_id": 999}
    invalid(bad)
    bad = deepcopy(PLAN)
    bad[2]["bindings"][0]["source"] = "coupons"
    invalid(bad)
    bad = deepcopy(PLAN)
    bad[1]["args"]["status"] = "all"
    invalid(bad)
    invalid(PLAN, approval_tools={"preview_order"})
    bad = deepcopy(PLAN)
    bad[2]["bindings"].append({"arg": "coupon_id", "source": "coupons", "select": "usable_coupon_ids"})
    invalid(bad)
    try:
        validate_dag(PLAN, user_text="查购物车和优惠券，然后帮我取消订单")
    except ValueError:
        pass
    else:
        raise AssertionError("mixed write command accepted into read-only DAG")
    invalid([PLAN[0], {"step_id": "o", "agent": "order_agent", "tool": "get_order_detail",
                      "args": {"order_no": "SG999"}}])
    print("OK DAG 权限、参数、重复 ID、循环、证据绑定、审批工具、虚构订单号")


def make_router(plan, *, mode="dag", agent=""):
    supervisor = SimpleNamespace(ainvoke=AsyncMock(return_value={
        "route": "business", "mode": mode, "agent": agent, "confidence": .99, "tasks": plan,
    }))
    index = SimpleNamespace(recall=AsyncMock(return_value=[
        {"agent": "account_agent", "score": .9, "example": "购物车"},
    ]))
    return IntentRouter(supervisor_llm=supervisor, example_index=index), supervisor


def ok(data):
    return json.dumps({"ok": True, "data": data}, ensure_ascii=False)


async def run_sse(router, query, mocks):
    focus, memory = AsyncMock(return_value=True), AsyncMock()
    coordinator = build_list_coordinator(focus_store=focus, memory_store=memory, timeout_s=.25)
    dispatcher = AgentDispatcher(router=router, agent_graphs={}, clarify_graph=None,
                                 list_coordinator=coordinator)
    write = AsyncMock(side_effect=AssertionError("DAG must be read-only"))
    with patch.dict(TOOL_BY_NAME, mocks), patch("app.graph1.node.execute_write_action", write):
        events = parse([f async for f in sse_events(
            agent_obj=dispatcher, messages=[("user", query)], focus=None, redis=None, key="k",
            turn_id=1, user_message=query, conversation_id=1, user_id=1, max_seconds=3)])
    write.assert_not_awaited()
    done, = [p for e, p in events if e == "done"]
    assert not done.get("ui_action") and not done.get("write_result")
    if done["status"] == "SENT":
        focus.assert_awaited_once()
        memory.assert_awaited_once()
    return done, events


async def check_cart_coupons():
    for mode in ("success", "source_failed", "trial_failed", "overflow", "empty_coupons"):
        cart_started, coupon_started = asyncio.Event(), asyncio.Event()
        completed = set()
        count = MAX_COUPONS + 1 if mode == "overflow" else 0 if mode == "empty_coupons" else 2
        rows = [{"id": 73+i, "templateId": 999+i, "title": f"测试券{i+1}",
                 "minAmount": 100, "offAmount": 20} for i in range(count)]

        async def cart(args):
            cart_started.set()
            await coupon_started.wait()
            completed.add("cart")
            return ok({"items": [{"productId": 17, "quantity": 2, "spec": "蓝色",
                                  "name": "测试商品", "selected": True}]})

        async def coupons(args):
            coupon_started.set()
            await cart_started.wait()
            completed.add("coupons")
            if mode == "source_failed":
                return '{"ok":false,"error_code":"upstream_error"}'
            assert args == {"status": "ok"}
            return ok(rows)

        async def preview(args):
            assert completed == {"cart", "coupons"}  # 汇合点必须等两个前驱。
            assert args["items"] == [{"product_id": 17, "quantity": 2, "spec": "蓝色"}]
            uid = args["coupon_id"]
            if mode == "trial_failed" and uid == 74:
                return '{"ok":false,"error_code":"upstream_error"}'
            # 第二张券才真正最划算（不能按优惠券面额推测）。
            return ok({"payAmount": 100 if uid is None else 90 if uid == 73 else 80,
                       "userCouponId": uid})

        mocks = {name: SimpleNamespace(ainvoke=AsyncMock(side_effect=fn))
                 for name, fn in [("get_cart", cart), ("get_my_coupons", coupons), ("preview_order", preview)]}
        router, supervisor = make_router(PLAN)
        done, events = await run_sse(router, QUERY, mocks)
        supervisor.ainvoke.assert_awaited_once()
        assert done["status"] == "SENT", done
        assert "测试商品" in done["content"]
        calls = mocks["preview_order"].ainvoke.await_args_list
        if mode == "source_failed":
            assert not calls and "依赖的查询未成功" in done["content"]
        else:
            assert {c.args[0]["coupon_id"] for c in calls} == {None, *(r["id"] for r in rows[:MAX_COUPONS])}
            assert len(calls) == 1 + min(count, MAX_COUPONS)
            assert any(e == "tool" and p["agent"] == "order_agent" for e, p in events)
            if mode == "success":
                assert "最低应付 80.00 元" in done["content"] and "方案：测试券2" in done["content"]
            elif mode in ("overflow", "trial_failed"):
                assert "暂不能确认全局最优" in done["content"]
            else:
                assert "最低应付 100.00 元" in done["content"]
        print("OK coupon DAG", mode)


async def check_ready_queue():
    """B 和 C 并行；D 依赖 B，不等待独立的 C。"""
    plan = [
        {"step_id": "orders", "agent": "order_agent", "tool": "list_my_orders"},
        {"step_id": "cart", "agent": "account_agent", "tool": "get_cart"},
        {"step_id": "sales", "agent": "after_sale_agent", "tool": "list_my_after_sales",
         "depends_on": ["orders"], "bindings": [
             {"arg": "order_no", "source": "orders", "select": "latest_order_no"}]},
    ]
    done_sales = asyncio.Event()

    async def orders(args):
        return ok({"items": [{"orderNo": "SG123", "status": "已完成"}]})

    async def cart(args):
        await done_sales.wait()
        return ok({"items": []})

    async def sales(args):
        assert args["order_no"] == "SG123"
        done_sales.set()
        return ok({"items": []})

    router, _ = make_router(plan)
    mocks = {name: SimpleNamespace(ainvoke=AsyncMock(side_effect=fn))
             for name, fn in [("list_my_orders", orders), ("get_cart", cart), ("list_my_after_sales", sales)]}
    done, _ = await run_sse(router, "看看购物车、最近订单和该订单的售后单", mocks)
    assert done["status"] == "SENT" and "SG123" in done["content"] and "购物车目前是空" in done["content"]
    print("OK DAG 就绪即调度，不等待无关慢分支")


async def check_order_precheck():
    plan = [
        {"step_id": "recent", "agent": "order_agent", "tool": "list_my_orders",
         "args": {"size": 1}},
        {"step_id": "detail", "agent": "order_agent", "tool": "get_order_detail",
         "depends_on": ["recent"], "bindings": [
             {"arg": "order_no", "source": "recent", "select": "latest_order_no"}]},
        {"step_id": "precheck", "agent": "after_sale_agent", "tool": "precheck_after_sale",
         "args": {"after_sale_type": "RETURN_REFUND"}, "depends_on": ["detail"],
         "bindings": [{"arg": "order_no", "source": "detail", "select": "order_no"}]},
    ]
    async def detail(args):
        assert args == {"order_no": "SG123"}
        return ok({"orderNo": "SG123", "status": "已完成", "payAmount": 99})

    async def precheck(args):
        assert args == {"order_no": "SG123", "after_sale_type": "RETURN_REFUND"}
        return ok({"decision": "eligible", "message": "符合申请条件", "max_refund_amount": 80})

    mocks = {
        "list_my_orders": SimpleNamespace(ainvoke=AsyncMock(return_value=ok({
            "items": [{"orderNo": "SG123", "status": "已完成"}]}))),
        "get_order_detail": SimpleNamespace(ainvoke=AsyncMock(side_effect=detail)),
        "precheck_after_sale": SimpleNamespace(ainvoke=AsyncMock(side_effect=precheck)),
    }
    router, _ = make_router(plan)
    done, _ = await run_sse(router, "查看最近一笔订单详情，能不能退货退款", mocks)
    assert done["status"] == "SENT", done
    assert "SG123" in done["content"] and "80.00 元" in done["content"] and "系统审核" in done["content"]
    print("OK 最近订单 -> 订单详情 -> 售后资格预检，订单号逐级绑定，零写入")


async def check_router():
    router, supervisor = make_router(PLAN)
    single = await router.route("查看我购物车里的商品")
    assert single.agent == "account_agent" and single.layer == "rule"
    single = await router.route("我有哪些优惠券")
    assert single.agent == "coupon_agent" and single.layer == "rule"
    supervisor.ainvoke.assert_not_awaited()
    result = await router.route(QUERY)
    assert not result.clarify and len(result.dag_tasks) == 3
    # L2 仅召回 account_agent，仍允许经过权限校验的三领域任务。
    bad = deepcopy(PLAN)
    bad[0]["depends_on"] = ["preview"]
    router, _ = make_router(bad)
    assert (await router.route(QUERY)).clarify
    router, _ = make_router([], mode="single", agent="order_agent")
    result = await router.route("取消订单 SG123")
    assert result.agent == "order_agent" and not result.dag_tasks
    print("OK Supervisor 单次结构化计划、简单查询直达、非法计划澄清、单域写路由")


if __name__ == "__main__":
    check_validation()
    asyncio.run(check_router())
    asyncio.run(check_cart_coupons())
    asyncio.run(check_ready_queue())
    asyncio.run(check_order_precheck())
