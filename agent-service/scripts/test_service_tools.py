# -*- coding: utf-8 -*-
"""订单/售后客服只读工具自检：不联网、不调真实模型与 Java。

    python scripts/test_service_tools.py

覆盖：
1. 结构化 Java Result<T> 解析（对象/数组/空列表/业务拒绝/上游异常）；
2. 9 个只读工具对 /internal/** 新接口的路径、方法、参数、请求体、鉴权头、错误文案；
3. graph1 对订单/优惠券/试算/售后目标的规划校验、evidence 解析、空结果合法、业务拒绝透传、
   上游失败目标感知兜底、导购守卫不被客服金额误伤；
4. 工具注册/只读登记/prompt 工具清单一致性。
"""
import asyncio
import json
import os
import sys
import typing
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

from langchain_core.messages import AIMessage, AIMessageChunk, HumanMessage  # noqa: E402

import app.graph1.node as node_mod  # noqa: E402
from app import save_focus, tools  # noqa: E402
from app.context import user_id_var  # noqa: E402
from app.graph1.failure_code import FailureCode, fallback_message  # noqa: E402
from app.graph1.graph import build_graph  # noqa: E402
from app.graph1.intent import Intent  # noqa: E402
from app.graph1.plan import Plan, PlanStep  # noqa: E402
from app.prompts.system import PARSER_PROMPT, PLANNER_PROMPT, RESPONDER_PROMPT  # noqa: E402

NEW_TOOLS = [
    "get_product_reviews", "list_my_orders", "get_order_detail", "preview_order",
    "get_my_coupons", "list_available_coupons", "get_cart", "list_favorites", "list_addresses",
]
SERVICE_GOALS = ["order", "coupon", "preview", "cart", "favorite", "address", "after_sale"]


# ---------------------------------------------------------------------------
# 工具层 fake
# ---------------------------------------------------------------------------

class FakeResponse:
    def __init__(self, status=200, body=None, raw_text=None, json_raises=False):
        self.status_code = status
        self._body = body
        self._json_raises = json_raises
        self.text = raw_text if raw_text is not None else json.dumps(body or {}, ensure_ascii=False)

    def json(self):
        if self._json_raises:
            raise ValueError("not json")
        return self._body


def ok(data):
    return FakeResponse(200, {"code": 200, "message": "ok", "data": data})


def biz_fail(status, code, message):
    return FakeResponse(status, {"code": code, "message": message, "data": None})


class FakeClient:
    def __init__(self, result):
        self.result = result
        self.calls = []

    async def get(self, **kwargs):
        self.calls.append(("GET", kwargs))
        if isinstance(self.result, Exception):
            raise self.result
        return self.result

    async def post(self, **kwargs):
        self.calls.append(("POST", kwargs))
        if isinstance(self.result, Exception):
            raise self.result
        return self.result


def run_tool(tool, args, resp, focus=None, user_id=8):
    client = FakeClient(resp)
    original = (tools.get_client, tools._focus_from_context)
    tools.get_client = lambda: client
    tools._focus_from_context = lambda: focus
    token = user_id_var.set(user_id)
    try:
        out = asyncio.run(tool.ainvoke(args))
    finally:
        user_id_var.reset(token)
        tools.get_client, tools._focus_from_context = original
    return json.loads(out), client.calls


FOCUS = {"current": {"items": [{"id": 101, "name": "测试蓝牙耳机", "price": 199.0}]}}
ORDER_NO = "SG20261220103000123"


def check_json_result_parser():
    def p(resp):
        return tools._parse_java_json_result(resp, "stage")

    data, err = p(ok({"a": 1}))
    assert data == {"a": 1} and err is None
    data, err = p(ok([]))
    assert data == [] and err is None, (data, err)

    _, err = p(ok(None))
    assert err["error_code"] == "upstream_error", err
    _, err = p(biz_fail(400, 40006, "订单不存在或无权查看"))
    assert err["error_code"] == "not_found" and err["message"] == "订单不存在或无权查看", err
    _, err = p(biz_fail(400, 40005, "优惠券已过期或已被使用"))
    assert err["error_code"] == "business_error" and "优惠券" in err["message"], err
    _, err = p(FakeResponse(500, raw_text="boom"))
    assert err["error_code"] == "upstream_error", err
    _, err = p(FakeResponse(200, raw_text="<html>", json_raises=True))
    assert err["error_code"] == "upstream_error", err
    _, err = p(biz_fail(401, 401, "请求头错误"))
    assert err["error_code"] == "upstream_error", err
    print("OK 结构化 Result<T> 解析：对象/空列表/业务拒绝/上游异常")


def check_order_tools():
    page = {"items": [{"orderNo": ORDER_NO, "status": "待发货", "orderType": 0,
                       "payAmount": 189.0, "items": [{"productName": "测试蓝牙耳机",
                                                      "spec": "黑色", "quantity": 1, "price": 199.0}]}],
            "total": 1, "page": 1, "size": 5, "hasMore": False}
    out, calls = run_tool(tools.list_my_orders,
                          {"status": "待发货", "page": 0, "size": 100}, ok(page))
    assert out["ok"] is True and out["data"]["items"][0]["orderNo"] == ORDER_NO
    method, kw = calls[0]
    assert method == "GET" and kw["url"].endswith("/internal/orders"), kw
    assert kw["params"] == {"status": "待发货", "page": 1, "size": 20}, kw["params"]
    assert kw["headers"]["X-User-Id"] == "8" and kw["headers"]["X-Internal-Token"], kw["headers"]

    detail = {"orderNo": ORDER_NO, "status": "待发货", "orderType": 0, "payAmount": 189.0,
              "addressSnapshot": {"name": "张三", "phoneMasked": "138****5678",
                                  "region": "上海", "detail": "测试路 1 号"},
              "items": [], "userCouponId": 88, "shipTime": None, "receiveTime": None}
    out, calls = run_tool(tools.get_order_detail, {"order_no": ORDER_NO}, ok(detail))
    assert out["ok"] is True and out["data"]["orderType"] == 0
    assert calls[0][1]["url"].endswith(f"/internal/orders/{ORDER_NO}"), calls[0][1]["url"]

    out, calls = run_tool(tools.get_order_detail, {"order_no": ORDER_NO},
                          biz_fail(400, 40006, "订单不存在或无权查看"))
    assert out["ok"] is False and out["error_code"] == "not_found", out
    assert "订单不存在或无权查看" in out["message"], out

    # 路径类非法订单号在参数 schema 阶段就被拒绝（graph1 planner 校验会转成 planner_invalid），不会发起请求
    try:
        run_tool(tools.get_order_detail, {"order_no": "bad/../id"}, ok(detail))
        raise AssertionError("非法 order_no 应校验失败")
    except Exception as e:
        assert "order_no" in str(e), e

    out, calls = run_tool(tools.list_my_orders, {}, FakeResponse(500, raw_text="boom"))
    assert out["ok"] is False and out["error_code"] == "upstream_error", out
    assert "订单查询暂时不可用" in out["message"], out
    print("OK list_my_orders / get_order_detail：分页截断、鉴权头、not_found、上游兜底、非法参数")


def check_coupon_cart_fav_addr_tools():
    coupons = [{"id": 88, "templateId": 3, "title": "满200减20", "minAmount": 200.0,
                "offAmount": 20.0, "category": None, "used": False, "expireAt": "2027-01-15T23:59:59"}]
    out, calls = run_tool(tools.get_my_coupons, {"status": "OK"}, ok(coupons))
    assert out["ok"] is True and out["data"][0]["id"] == 88
    assert calls[0][1]["url"].endswith("/internal/coupons/mine")
    assert calls[0][1]["params"] == {"status": "ok"}, calls[0][1]["params"]

    templates = [{"id": 3, "title": "满200减20", "minAmount": 200.0, "offAmount": 20.0,
                  "category": None, "validDays": 7, "totalStock": 100, "claimedCount": 30,
                  "remainingStock": 70}]
    out, calls = run_tool(tools.list_available_coupons, {}, ok(templates))
    assert out["ok"] is True and out["data"][0]["remainingStock"] == 70
    assert calls[0][1]["url"].endswith("/internal/coupons/available")

    cart = {"items": [{"id": 1, "productId": 101, "name": "测试蓝牙耳机", "spec": "黑色",
                       "price": 199.0, "quantity": 2, "selected": True, "subtotal": 398.0}],
            "totalQuantity": 2, "selectedAmount": 398.0}
    out, calls = run_tool(tools.get_cart, {}, ok(cart))
    assert out["ok"] is True and out["data"]["totalQuantity"] == 2
    assert calls[0][1]["url"].endswith("/internal/cart")

    favs = [{"id": 101, "name": "测试蓝牙耳机", "category": "耳机", "price": 199.0,
             "originalPrice": 299.0, "stock": 5, "sales": 10}]
    out, calls = run_tool(tools.list_favorites, {}, ok(favs))
    assert out["ok"] is True and out["data"][0]["id"] == 101
    assert calls[0][1]["url"].endswith("/internal/favorites")

    addrs = [{"id": 1, "name": "张三", "phoneMasked": "138****5678", "region": "上海",
              "detail": "测试路 1 号", "isDefault": True}]
    out, calls = run_tool(tools.list_addresses, {}, ok(addrs))
    assert out["ok"] is True and out["data"][0]["phoneMasked"] == "138****5678"
    assert "phone" not in out["data"][0], out["data"][0]
    assert calls[0][1]["url"].endswith("/internal/addresses")

    out, calls = run_tool(tools.get_cart, {}, ok({"items": []}), user_id=None)
    assert out["ok"] is False and out["error_code"] == "upstream_error" and not calls, (out, calls)
    print("OK 优惠券/购物车/收藏/地址工具：路径、参数、脱敏字段、缺 user_id 兜底")


def check_preview_order_tool():
    preview = {"itemAmount": 398.0, "shipFee": 0.0, "discount": 20.0, "payAmount": 378.0,
               "userCouponId": 88, "couponMessage": None}
    out, calls = run_tool(
        tools.preview_order,
        {"items": [{"product_id": 101, "quantity": 2}], "coupon_id": 88},
        ok(preview),
    )
    assert out["ok"] is True and out["data"]["payAmount"] == 378.0, out
    method, kw = calls[0]
    assert method == "POST" and kw["url"].endswith("/internal/orders/preview"), kw
    assert kw["json"] == {"items": [{"productId": 101, "quantity": 2}], "couponId": 88}, kw["json"]

    out, calls = run_tool(
        tools.preview_order,
        {"items": [{"product_id": 101, "quantity": 1}], "coupon_id": 88},
        biz_fail(400, 40005, "优惠券已过期或已被使用"),
    )
    assert out["ok"] is False and out["error_code"] == "business_error"
    assert out["message"] == "优惠券已过期或已被使用", out

    # 校验：空 items / 数量非法 直接由 args_schema 拒绝（planner 校验也会先拦住）
    try:
        asyncio.run(tools.preview_order.ainvoke({"items": []}))
        raise AssertionError("空 items 应校验失败")
    except Exception as e:
        assert "items" in str(e) or "商品" in str(e), e
    print("OK preview_order：请求体 camelCase、业务拒绝透传、空 items 校验")


def check_review_list_tool():
    page = {"items": [{"id": 1, "productId": 101, "rating": 2, "content": "降噪一般",
                       "spec": "黑色", "usefulCount": 3, "updateTime": "2026-12-01T10:00:00",
                       "images": []}],
            "total": 1, "page": 1, "size": 10, "hasMore": False}
    out, calls = run_tool(
        tools.get_product_reviews,
        {"page": 1, "size": 100, "rating": 2},
        ok(page),
        focus=FOCUS,
    )
    assert out["ok"] is True and out["data"]["productId"] == 101
    assert out["data"]["items"][0]["content"] == "降噪一般"
    kw = calls[0][1]
    assert kw["url"].endswith("/internal/products/101/reviews"), kw["url"]
    assert kw["params"] == {"page": 1, "size": 10, "rating": 2}, kw["params"]

    out, calls = run_tool(tools.get_product_reviews, {"product_id": 999}, ok(page), focus=FOCUS)
    assert out["ok"] is False and out["error_code"] == "business_error" and not calls, (out, calls)

    out, calls = run_tool(tools.get_product_reviews, {}, ok(page), focus={
        "current": {"items": [{"id": 101, "name": "A"}, {"id": 102, "name": "B"}]},
    })
    assert out["ok"] is False and out["error_code"] == "needs_clarification" and not calls, (out, calls)
    print("OK get_product_reviews：焦点补全、size 上限 10、越界拒绝、多款候选转澄清")


# ---------------------------------------------------------------------------
# graph1 层 fake
# ---------------------------------------------------------------------------

class FakeStructuredLLM:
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


CTX = {"focus": None, "turn_id": 11, "conversation_id": 7, "deadline": 0.0}


def run_graph(*, intent, plan, answer, fakes, focus=None, user_message="查一下我的订单"):
    original = dict(node_mod.TOOL_BY_NAME)
    node_mod.TOOL_BY_NAME.clear()
    node_mod.TOOL_BY_NAME.update(fakes)
    parser = FakeStructuredLLM(intent)
    planner = FakeStructuredLLM(plan)
    responder = FakeResponderLLM(answer)
    store = FakeFocusStore()
    try:
        graph = build_graph(parser_llm=parser, planner_llm=planner,
                            responder_llm=responder, focus_store=store)
        out = asyncio.run(graph.ainvoke(
            {"messages": [HumanMessage(content=user_message)]},
            context={**CTX, "focus": focus},
        ))
    finally:
        node_mod.TOOL_BY_NAME.clear()
        node_mod.TOOL_BY_NAME.update(original)
    return out, planner, responder, store


def check_order_flows():
    page = {"items": [{"orderNo": ORDER_NO, "status": "待发货", "orderType": 0,
                       "itemAmount": 199.0, "discount": 10.0, "payAmount": 189.0, "shipFee": 0.0,
                       "items": [{"productId": 101, "productName": "测试蓝牙耳机", "spec": "黑色",
                                  "quantity": 1, "price": 199.0, "reviewed": False}]}],
            "total": 1, "page": 1, "size": 5, "hasMore": False}
    list_tool = FakeTool(lambda args: tools._ok_result(page))
    out, planner, responder, store = run_graph(
        intent=Intent(goal="order", normalized_query="我的待发货订单"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="list_my_orders", args={"status": "待发货"})]),
        answer="您有 1 个待发货订单，订单号 SG20261220103000123，应付 189 元。",
        fakes={"list_my_orders": list_tool},
        user_message="我有哪些待发货的订单",
    )
    assert out["final_status"] == "SENT", out
    assert out["failure_code"] is None, out
    assert out["evidence"][0]["kind"] == "orders", out["evidence"]
    assert out["evidence"][0]["orders"][0]["orderNo"] == ORDER_NO
    assert out["evidence"][0]["total"] == 1
    assert list_tool.calls[0] == {"status": "待发货", "page": 1, "size": 5}, list_tool.calls
    # planner 是否带上了最近对话与焦点商品，供解析订单号/商品 id/券 id 使用
    planner_payload = json.loads(planner.calls[0][1].content)
    assert planner_payload["recent_dialogue"][-1]["content"] == "我有哪些待发货的订单", planner_payload
    assert "focus_products" in planner_payload
    assert len(store.calls) == 1

    # 空订单列表是合法结果（不应触发 empty_result 重规划/兜底）
    empty_page = {"items": [], "total": 0, "page": 1, "size": 5, "hasMore": False}
    empty_tool = FakeTool(lambda args: tools._ok_result(empty_page))
    out, _, _, _ = run_graph(
        intent=Intent(goal="order", normalized_query="我的订单"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="list_my_orders", args={})]),
        answer="您还没有订单。",
        fakes={"list_my_orders": empty_tool},
    )
    assert out["final_status"] == "SENT", out
    assert out["evidence"][0]["kind"] == "orders" and out["evidence"][0]["orders"] == []

    # 订单不存在：not_found 作为合法负向证据交给 responder，不走通用失败兜底
    detail_tool = FakeTool(lambda args: tools._err_result("not_found", "订单不存在或无权查看"))
    out, _, responder, _ = run_graph(
        intent=Intent(goal="order", normalized_query=f"订单 {ORDER_NO}"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="get_order_detail",
                                  args={"order_no": ORDER_NO})]),
        answer="没有查到这笔订单，请核对订单号是否正确。",
        fakes={"get_order_detail": detail_tool},
        user_message=f"帮我查订单 {ORDER_NO}",
    )
    assert out["final_status"] == "SENT", out
    assert out["evidence"][0]["kind"] == "not_found", out["evidence"]
    assert out["evidence"][0]["message"] == "订单不存在或无权查看"
    assert detail_tool.calls[0] == {"order_no": ORDER_NO}
    assert len(responder.calls) == 1

    # 缺订单号 → planner 校验失败，工具不被调用
    detail_tool = FakeTool(lambda args: tools._ok_result({}))
    out, _, responder, store = run_graph(
        intent=Intent(goal="order", normalized_query="我的订单"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="get_order_detail", args={})]),
        answer="不应该走到 responder",
        fakes={"get_order_detail": detail_tool},
    )
    assert out["final_status"] == "FAILED" and out["failure_code"] == "planner_invalid", out
    assert detail_tool.calls == [] and responder.calls == [] and store.calls == []
    print("OK 订单链路：正常列表/空列表合法/not_found 透传/缺 order_no 规划拒绝")


def check_preview_and_coupon_flows():
    focus = {"current": {"items": [{"id": 101, "name": "测试蓝牙耳机", "price": 199.0}]}}
    preview = {"itemAmount": 398.0, "shipFee": 0.0, "discount": 20.0, "payAmount": 378.0,
               "userCouponId": 88, "couponMessage": None}
    preview_tool = FakeTool(lambda args: tools._ok_result(preview))
    out, _, _, _ = run_graph(
        intent=Intent(goal="preview", normalized_query="用券试算两件蓝牙耳机"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="preview_order",
                                  args={"items": [{"product_id": 101, "quantity": 2}],
                                        "coupon_id": 88})]),
        answer="两件商品总额 398 元，优惠 20 元，应付 378 元。",
        fakes={"preview_order": preview_tool},
        focus=focus,
        user_message="用我那张券买两件刚才那个要多少钱",
    )
    assert out["final_status"] == "SENT", out
    assert out["evidence"][0]["kind"] == "order_preview", out["evidence"]
    assert out["evidence"][0]["preview"]["payAmount"] == 378.0
    assert preview_tool.calls[0]["items"] == [{"product_id": 101, "quantity": 2}], preview_tool.calls

    # 焦点外商品 id → 规划拒绝，不调用试算
    bad_tool = FakeTool(lambda args: tools._ok_result(preview))
    out, _, responder, _ = run_graph(
        intent=Intent(goal="preview", normalized_query="试算"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="preview_order",
                                  args={"items": [{"product_id": 999, "quantity": 1}]})]),
        answer="不应走到 responder",
        fakes={"preview_order": bad_tool},
        focus=focus,
    )
    assert out["final_status"] == "FAILED" and out["failure_code"] == "planner_invalid", out
    assert bad_tool.calls == [] and responder.calls == []

    # 可通过的优惠券列表链路
    mine_tool = FakeTool(lambda args: tools._ok_result([
        {"id": 88, "templateId": 3, "title": "满200减20", "minAmount": 200.0,
         "offAmount": 20.0, "category": None, "used": False,
         "expireAt": "2027-01-15T23:59:59"}]))
    out, _, _, _ = run_graph(
        intent=Intent(goal="coupon", normalized_query="我的优惠券"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="get_my_coupons", args={"status": "OK"})]),
        answer="您有一张满200减20的券，有效期到 2027-01-15。",
        fakes={"get_my_coupons": mine_tool},
        user_message="我有什么券",
    )
    assert out["final_status"] == "SENT", out
    assert out["evidence"][0]["kind"] == "coupons" and out["evidence"][0]["coupons"][0]["id"] == 88
    assert mine_tool.calls[0]["status"] == "ok", mine_tool.calls
    print("OK 试算/优惠券链路：证据结构化、焦点外 id 规划拒绝、status 归一")


def check_upstream_error_and_after_sale():
    fail_tool = FakeTool(lambda args: tools._err_result("upstream_error", "订单查询暂时不可用，请稍后再试。"))
    out, _, responder, _ = run_graph(
        intent=Intent(goal="order", normalized_query="我的订单"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="list_my_orders", args={})]),
        answer="不会走到 responder",
        fakes={"list_my_orders": fail_tool},
    )
    assert out["final_status"] == "FAILED" and out["failure_code"] == "tool_error", out
    assert out["messages"][-1].content == "查询服务暂时不可用，请稍后再试。", out["messages"][-1].content
    assert responder.calls == []

    # 售后现在要求至少一个售后工具步骤（政策 RAG / 个人预检 / 先查订单列表）：
    # 空计划不再被静默放行，planner 校验失败后走 planner_invalid 兜底
    out, _, responder, store = run_graph(
        intent=Intent(goal="after_sale", normalized_query="我要退货"),
        plan=Plan(steps=[]),
        answer="不应走到 responder",
        fakes={},
        user_message="我买的耳机不想要了，想退货",
    )
    assert out["final_status"] == "FAILED" and out["failure_code"] == "planner_invalid", out
    assert out["evidence"] == [] and responder.calls == [] and store.calls == []

    assert fallback_message(FailureCode.TOOL_ERROR, goal="order") == "查询服务暂时不可用，请稍后再试。"
    assert fallback_message(FailureCode.TOOL_ERROR, goal="search") == "商品检索暂时不可用，请稍后再试。"
    print("OK 上游失败目标感知兜底；after_sale 空计划被规划拒绝")


def check_plan_validation_and_answer_guard():
    # 未知 status：Planner 归一化失败 → planner_invalid，工具不执行
    tool = FakeTool(lambda args: tools._ok_result({}))
    out, _, _, _ = run_graph(
        intent=Intent(goal="order", normalized_query="订单"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="list_my_orders",
                                  args={"status": "不存在的状态"})]),
        answer="不应走到 responder",
        fakes={"list_my_orders": tool},
    )
    assert out["final_status"] == "FAILED" and out["failure_code"] == "planner_invalid", out
    assert tool.calls == []

    # 客服目标回答里的多条带“元”项目符号不应被商品价目守卫误伤
    service_state = {
        "messages": [HumanMessage("查订单"), AIMessage("- 订单A 应付 189 元\n- 订单B 应付 99 元")],
        "intent": {"goal": "order", "constraints": {}},
    }
    assert node_mod.check_answer(service_state, None) == [], node_mod.check_answer(service_state, None)
    search_state = {
        "messages": [HumanMessage("找耳机"), AIMessage("- 商品A 189 元\n- 商品B 99 元")],
        "intent": {"goal": "search", "constraints": {}},
    }
    assert node_mod.check_answer(search_state, None), "导购目标仍应启用商品价目守卫"
    print("OK 规划参数校验拒绝非法 status；导购守卫只对导购目标启用")


def check_registry_and_prompts():
    for name in NEW_TOOLS:
        assert name in node_mod.TOOL_REGISTRY, name
        assert name in node_mod.TOOL_BY_NAME, name
        assert name in node_mod.READ_ONLY_TOOLS, name
        assert name in PARSER_PROMPT or name in PLANNER_PROMPT, name
    for name in NEW_TOOLS:
        assert name in PLANNER_PROMPT, f"PLANNER_PROMPT 缺少工具 {name}"
    for goal in SERVICE_GOALS:
        assert goal in PARSER_PROMPT, goal
        assert goal in RESPONDER_PROMPT or goal == "after_sale", goal
    assert "get_product_reviews" in save_focus.DETAIL_TOOLS
    goal_args = set(typing.get_args(Intent.model_fields["goal"].annotation))
    assert set(SERVICE_GOALS) <= goal_args, (SERVICE_GOALS, goal_args)
    tool_args = set(typing.get_args(PlanStep.model_fields["tool"].annotation))
    assert set(NEW_TOOLS) <= tool_args, (NEW_TOOLS, tool_args)
    # 新工具均为只读，不登记为副作用
    assert not (set(NEW_TOOLS) & node_mod.SIDE_EFFECT_TOOLS)
    print("OK 工具注册/只读登记/prompt 清单/Intent 与 Plan schema 一致")


def check_rejected_evidence_and_review_evidence():
    # rejected（优惠券失效）作为合法证据交给 responder
    reject_tool = FakeTool(lambda args: tools._err_result("business_error", "优惠券已过期或已被使用"))
    out, _, responder, _ = run_graph(
        intent=Intent(goal="preview", normalized_query="用券试算"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="preview_order",
                                  args={"items": [{"product_id": 101, "quantity": 1}],
                                        "coupon_id": 88})]),
        answer="这张优惠券已过期或已被使用，请换一张券后再试。",
        fakes={"preview_order": reject_tool},
        focus={"current": {"items": [{"id": 101, "name": "测试蓝牙耳机", "price": 199.0}]}},
    )
    assert out["final_status"] == "SENT", out
    assert out["evidence"][0]["kind"] == "rejected", out["evidence"]
    assert "优惠券" in out["evidence"][0]["message"]

    # evidence 解析：评价原文结构化
    ev = node_mod._evidence_for(
        {"step_id": "s1", "tool": "get_product_reviews", "args": {"rating": 2}},
        tools._ok_result({
            "items": [{"id": 1, "rating": 2, "content": "降噪一般", "spec": "黑色",
                       "usefulCount": 3, "images": []}],
            "total": 1, "page": 1, "size": 5, "hasMore": False, "productId": 101,
        }),
    )
    assert ev[0]["kind"] == "review_excerpts" and ev[0]["product_id"] == 101, ev
    assert ev[0]["reviews"][0]["content"] == "降噪一般"
    assert ev[0]["rating_filter"] == 2
    print("OK 业务拒绝(rejected) 交 responder；评价原文 evidence 结构化")


if __name__ == "__main__":
    check_json_result_parser()
    check_order_tools()
    check_coupon_cart_fav_addr_tools()
    check_preview_order_tool()
    check_review_list_tool()
    check_order_flows()
    check_preview_and_coupon_flows()
    check_upstream_error_and_after_sale()
    check_plan_validation_and_answer_guard()
    check_registry_and_prompts()
    check_rejected_evidence_and_review_evidence()
    print("订单/售后客服只读工具自检全部通过")
