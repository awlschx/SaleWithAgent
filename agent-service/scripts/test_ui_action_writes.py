# -*- coding: utf-8 -*-
"""Agent 写执行自检：Tier A 直写、Tier B 确认卡片（暂停/确认/取消）、写结果硬校验、SSE approval 协议。"""
import asyncio
import json
import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "scripts"))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

from langchain_core.messages import AIMessage, AIMessageChunk, HumanMessage  # noqa: E402
from langgraph.checkpoint.memory import InMemorySaver  # noqa: E402
from langgraph.types import Command  # noqa: E402

import test_after_sale_policy as th  # noqa: E402
import test_sse as ts  # noqa: E402
from app.graph1 import ui_action_writes as uw  # noqa: E402
from app.graph1.graph import build_graph  # noqa: E402
from app.graph1.intent import Intent  # noqa: E402
from app.graph1.plan import Plan, PlanStep  # noqa: E402
from app.graph1.runtime import thread_config  # noqa: E402
from app.graph1.ui_actions import UiActionProposal  # noqa: E402
from app import tools  # noqa: E402


def _ok_intent(goal="coupon", q="领取优惠券"):
    return Intent(goal=goal, normalized_query=q)


class _WriteStub:
    def __init__(self, response=None, error=None):
        self.response = response or {}
        self.error = error
        self.calls = []

    async def __call__(self, action, params, idem):
        self.calls.append((action, dict(params), idem))
        if self.error is not None:
            return None, self.error
        return self.response, None


def _run_checkpointed(*, intent, plan, answer, fakes, user_message="", conv_id=9001, focus=None):
    original_tools = dict(th.node_mod.TOOL_BY_NAME)
    th.node_mod.TOOL_BY_NAME.clear()
    th.node_mod.TOOL_BY_NAME.update(fakes)
    try:
        checkpointer = InMemorySaver()
        graph = build_graph(
            parser_llm=th.FakeStructuredLLM(intent),
            planner_llm=th.FakeStructuredLLM(plan),
            responder_llm=th.FakeResponderLLM(answer),
            focus_store=th.FakeFocusStore(),
            checkpointer=checkpointer,
        )
        ctx = {"focus": focus, "turn_id": 1, "conversation_id": conv_id, "deadline": 0.0}
        config = thread_config(conv_id)
        first = asyncio.run(graph.ainvoke(
            {"messages": [HumanMessage(content=user_message)]}, config=config, context=ctx,
        ))
        return graph, config, ctx, first
    finally:
        th.node_mod.TOOL_BY_NAME.clear()
        th.node_mod.TOOL_BY_NAME.update(original_tools)


def check_direct_write_coupon():
    tpl_tool = th.FakeTool(lambda args: tools._ok_result([
        {"id": 3, "title": "满300减50", "minAmount": 300, "offAmount": 50},
    ]))
    stub = _WriteStub(response={
        "coupon": {"id": 1, "templateId": 3, "title": "满300减50", "used": False},
        "alreadyOwned": False,
    })
    old = uw._internal_agent_write_request
    uw._internal_agent_write_request = stub
    try:
        out, _, _, _ = th.run_graph(
            intent=_ok_intent("coupon"),
            plan=Plan(
                steps=[PlanStep(step_id="s1", tool="list_available_coupons", args={})],
                ui_action=UiActionProposal(action="coupon_claim", params={"couponTitle": "满300减50"}),
            ),
            answer="已为您领取优惠券「满300减50」。",
            fakes={"list_available_coupons": tpl_tool},
            user_message="帮我领取满300减50的优惠券",
        )
        assert out["final_status"] == "SENT", out
        assert out["write_result"]["ok"] is True
        assert out["write_result"]["action"] == "coupon_claim"
        assert out["ui_action"] is None, "直写完成后不应再下发 UI 卡片"
        assert len(stub.calls) == 1
        action_name, body, idem = stub.calls[0]
        assert action_name == "coupon_claim" and body == {"couponTemplateId": 3}
        assert idem == out["write_result"]["action_id"] and len(idem) >= 32
        assert "已为您领取优惠券" in out["messages"][-1].content
    finally:
        uw._internal_agent_write_request = old
    print("OK Tier A 直写：优惠券门禁补全 templateId → 调用写桥接 → 回读 write_result → 无 UI 卡片")


def check_direct_write_failure_answer_guard():
    tpl_tool = th.FakeTool(lambda args: tools._ok_result([
        {"id": 3, "title": "满300减50", "minAmount": 300, "offAmount": 50},
    ]))
    stub = _WriteStub(error={"error_code": "business_error", "message": "优惠券已领完或已下架", "uncertain": False})
    old = uw._internal_agent_write_request
    uw._internal_agent_write_request = stub
    try:
        out, _, _, _ = th.run_graph(
            intent=_ok_intent("coupon"),
            plan=Plan(
                steps=[PlanStep(step_id="s1", tool="list_available_coupons", args={})],
                ui_action=UiActionProposal(action="coupon_claim", params={"couponTitle": "满300减50"}),
            ),
            answer="领取失败：该优惠券已领完或已下架，您可以稍后再试。",
            fakes={"list_available_coupons": tpl_tool},
            user_message="帮我领取满300减50的优惠券",
        )
        assert out["final_status"] == "SENT", out
        assert out["write_result"]["ok"] is False and out["write_result"]["uncertain"] is False
        # 失败却声称成功 → 硬校验 fallback
        out, _, _, _ = th.run_graph(
            intent=_ok_intent("coupon"),
            plan=Plan(
                steps=[PlanStep(step_id="s1", tool="list_available_coupons", args={})],
                ui_action=UiActionProposal(action="coupon_claim", params={"couponTitle": "满300减50"}),
            ),
            answer="已领取成功，请到我的优惠券查看。",
            fakes={"list_available_coupons": tpl_tool},
            user_message="帮我领取满300减50的优惠券",
        )
        assert out["final_status"] == "FAILED", out
        assert out["failure_code"] == "ui_action_answer_invalid", out
    finally:
        uw._internal_agent_write_request = old
    print("OK 直写失败：write_result ok=false；答非所称成功会被硬校验兜底")


def check_stream_write_failure_never_exposes_success():
    from langchain_core.language_models.fake_chat_models import GenericFakeChatModel

    draft = "已领取成功，请到我的优惠券查看。"
    message = "帮我领取满300减50的优惠券"
    stub = _WriteStub(error={"error_code": "business_error", "message": "优惠券已领完", "uncertain": False})
    original_write = uw._internal_agent_write_request
    original_tools = dict(th.node_mod.TOOL_BY_NAME)
    uw._internal_agent_write_request = stub
    th.node_mod.TOOL_BY_NAME["list_available_coupons"] = th.FakeTool(lambda args: tools._ok_result([
        {"id": 3, "title": "满300减50", "minAmount": 300, "offAmount": 50},
    ]))
    try:
        graph = build_graph(
            parser_llm=th.FakeStructuredLLM(_ok_intent("coupon")),
            planner_llm=th.FakeStructuredLLM(Plan(
                steps=[PlanStep(step_id="s1", tool="list_available_coupons", args={})],
                ui_action=UiActionProposal(action="coupon_claim", params={"couponTitle": "满300减50"}),
            )),
            responder_llm=GenericFakeChatModel(messages=iter([AIMessage(content=draft)])),
        )
        frames = asyncio.run(ts.collect(
            agent_obj=graph, messages=[("user", message)], focus=None, redis=ts.FakeRedis(),
            key="k", turn_id=1, user_message=message, conversation_id=1,
        ))
        events = ts.parse(frames)
        write_events = [data for event, data in events
                        if event == "tool" and data.get("name") == "write:coupon_claim"]
        assert write_events and write_events[0].get("action_id"), events
        assert events[-1][1]["status"] == "FAILED", events
        assert draft not in "".join(frames), frames
        assert len(stub.calls) == 1
    finally:
        uw._internal_agent_write_request = original_write
        th.node_mod.TOOL_BY_NAME.clear()
        th.node_mod.TOOL_BY_NAME.update(original_tools)
    print("OK 真实写操作失败后，模型生成的成功陈述从未进入 SSE")


def _order_tool(order_no="SG202612220001", status="待发货"):
    order = {
        "orderNo": order_no, "status": status, "orderType": 0, "afterSaleActive": False,
        "items": [{"orderItemId": 1, "productId": 2, "spec": "默认", "name": "耳机", "quantity": 1}],
    }
    return th.FakeTool(lambda args: tools._ok_result(order))


def check_confirm_order_cancel_approve():
    stub = _WriteStub(response={"orderNo": "SG202612220001", "status": "已取消"})
    old = uw._internal_agent_write_request
    uw._internal_agent_write_request = stub
    try:
        plan = Plan(
            steps=[PlanStep(step_id="s1", tool="get_order_detail", args={"order_no": "SG202612220001"})],
            ui_action=UiActionProposal(action="order_cancel", params={"orderNo": "SG202612220001"}),
        )
        graph, config, ctx, first = _run_checkpointed(
            intent=Intent(goal="order", normalized_query="取消订单"),
            plan=plan,
            answer="已为您取消订单 SG202612220001。",
            fakes={"get_order_detail": _order_tool()},
            user_message="帮我取消订单 SG202612220001",
        )
        assert first["final_status"] == "AWAITING", first
        assert "__interrupt__" in first
        approval = first["approval"]
        assert approval["status"] == "pending" and approval["kind"] == "action_write"
        assert approval["action"] == "order_cancel"
        assert "SG202612220001" in approval["summary"] and "当前状态：待发货" in approval["summary"]
        assert stub.calls == [], "确认前不得执行写接口"
        assert first["messages"][-1].content.startswith("该操作需要你确认后才会执行")
        resumed = asyncio.run(graph.ainvoke(Command(resume="确认执行"), config=config, context=ctx))
        assert resumed["final_status"] == "SENT", resumed
        assert resumed["approval"]["status"] == "approved"
        assert resumed["write_result"]["ok"] is True
        assert resumed["ui_action"] is None
        assert len(stub.calls) == 1
        action_name, body, idem = stub.calls[0]
        assert action_name == "order_cancel" and body == {"orderNo": "SG202612220001"}
        assert idem == approval["action_id"]
        assert "已为您取消订单" in resumed["messages"][-1].content
    finally:
        uw._internal_agent_write_request = old
    print("OK Tier B 确认执行：先 AWAITING 卡片摘要（不写），用户确认后才调用写接口并返回真实结果")


def check_confirm_reject_and_direct_gate():
    stub = _WriteStub(response={"orderNo": "SG202612220001", "status": "已取消"})
    old = uw._internal_agent_write_request
    uw._internal_agent_write_request = stub
    try:
        plan = Plan(
            steps=[PlanStep(step_id="s1", tool="get_order_detail", args={"order_no": "SG202612220001"})],
            ui_action=UiActionProposal(action="order_cancel", params={"orderNo": "SG202612220001"}),
        )
        graph, config, ctx, first = _run_checkpointed(
            intent=Intent(goal="order", normalized_query="取消订单"),
            plan=plan, answer="已为您取消订单 SG202612220001。",
            fakes={"get_order_detail": _order_tool()},
            user_message="帮我取消订单 SG202612220001", conv_id=9002,
        )
        assert first["final_status"] == "AWAITING"
        out = asyncio.run(graph.ainvoke(Command(resume="取消"), config=config, context=ctx))
        assert out["final_status"] == "CANCELLED", out
        assert out["approval"]["status"] == "rejected"
        assert stub.calls == []
        assert "已取消该操作" in out["messages"][-1].content
        # 写前门禁：订单状态已变化（证据不允许）时不应进入确认态
        graph2, _, _, first2 = _run_checkpointed(
            intent=Intent(goal="order", normalized_query="取消订单"), plan=plan,
            answer="订单已完成，当前不能取消。",
            fakes={"get_order_detail": _order_tool(status="已完成")},
            user_message="帮我取消订单 SG202612220001", conv_id=9003,
        )
        assert first2["final_status"] == "SENT" and first2.get("ui_action") is None
        assert stub.calls == []
    finally:
        uw._internal_agent_write_request = old
    print("OK Tier B 取消：不执行写；写前证据不满足时不弹确认卡片")


def check_confirm_after_sale_return_guard():
    ticket = {
        "ticketNo": "AS202612220001", "orderNo": "SG202612220001", "afterSaleType": "RETURN_REFUND",
        "status": "APPROVED", "returnCompany": None, "returnTrackingNo": None,
    }
    ticket_tool = th.FakeTool(lambda args: tools._ok_result(ticket))
    stub = _WriteStub(response={"ticket": {**ticket, "status": "RETURNING", "returnCompany": "顺丰",
                                             "returnTrackingNo": "SF123456"}})
    old = uw._internal_agent_write_request
    uw._internal_agent_write_request = stub
    try:
        plan = Plan(
            steps=[PlanStep(step_id="s1", tool="get_after_sale_detail", args={"ticket_no": "AS202612220001"})],
            ui_action=UiActionProposal(
                action="after_sale_return", params={
                    "ticketNo": "AS202612220001", "returnCompany": "顺丰", "returnTrackingNo": "SF123456",
                },
            ),
        )
        graph, config, ctx, first = _run_checkpointed(
            intent=Intent(goal="after_sale", normalized_query="填写退货物流"),
            plan=plan, answer="已为您提交退货物流：顺丰 SF123456。",
            fakes={"get_after_sale_detail": ticket_tool},
            user_message="售后单 AS202612220001 退货物流是顺丰 SF123456", conv_id=9004,
        )
        assert first["final_status"] == "AWAITING", first
        assert "顺丰" in first["approval"]["summary"] and "SF123456" in first["approval"]["summary"]
        out = asyncio.run(graph.ainvoke(Command(resume="确认执行"), config=config, context=ctx))
        assert out["final_status"] == "SENT", out
        assert out["write_result"]["ok"] is True
        assert len(stub.calls) == 1 and stub.calls[0][0] == "after_sale_return"
        assert stub.calls[0][1] == {
            "ticketNo": "AS202612220001", "returnCompany": "顺丰", "returnTrackingNo": "SF123456",
        }
        assert "已为您提交退货物流" in out["messages"][-1].content
    finally:
        uw._internal_agent_write_request = old
    print("OK Tier B 退货物流：确认卡片展示物流信息，写后更新售后证据并放行真实完成陈述")


def check_stream_approval_protocol():
    approval = {
        "id": "appr1", "kind": "action_write", "status": "pending", "action": "order_cancel",
        "action_id": "a1", "title": "取消订单", "summary": "取消订单 SG1", "risk_level": "medium",
    }
    events = [
        ("values", {
            "messages": [HumanMessage("取消订单"), AIMessage("以下操作需要你确认后才会执行")],
            "final_status": "AWAITING", "phase": "awaiting_action_approval", "approval": approval, "ui_action": None,
        }),
    ]
    frames = asyncio.run(ts.collect(
        agent_obj=ts.FakeAgent(events), messages=[("user", "取消订单")], focus=None,
        redis=ts.FakeRedis(), key="k", turn_id=1, user_message="取消订单",
        conversation_id=1, heartbeat_s=5,
    ))
    evs = ts.parse(frames)
    names = [e for e, _ in evs]
    assert "approval" in names and names[-1] == "done", evs
    appr_ev = [d for e, d in evs if e == "approval"][-1]
    done = [d for e, d in evs if e == "done"][-1]
    assert appr_ev["id"] == "appr1" and done["approval"]["status"] == "pending"
    assert "ui_action" not in done and done["status"] == "SENT"

    resolved = {**approval, "status": "approved", "decision": "确认执行"}
    events2 = [
        ("values", {
            "messages": [HumanMessage("确认执行"), AIMessage("已为您取消订单 SG1。")],
            "final_status": "SENT", "phase": "done", "approval": resolved, "ui_action": None,
            "write_result": {"ok": True, "action": "order_cancel", "summary": "订单 SG1 已取消。", "uncertain": False},
        }),
    ]
    frames = asyncio.run(ts.collect(
        agent_obj=ts.FakeAgent(events2), messages=[("user", "确认执行")], focus=None,
        redis=ts.FakeRedis(), key="k", turn_id=2, user_message="确认执行",
        conversation_id=1, heartbeat_s=5,
    ))
    evs = ts.parse(frames)
    names = [e for e, _ in evs]
    assert "approval_resolved" in names and names[-1] == "done", evs
    res = [d for e, d in evs if e == "approval_resolved"][-1]
    done = [d for e, d in evs if e == "done"][-1]
    assert res["id"] == "appr1" and res["status"] == "approved"
    assert done["approval_resolution"]["status"] == "approved"
    assert done["write_result"]["ok"] is True and done["write_result"]["action"] == "order_cancel"
    assert "ui_action" not in done
    print("OK SSE 协议：approval 待确认事件/done.approval；approval_resolved + done.approval_resolution/write_result")


def check_confirmation_summary_helpers():
    order_ev = {"kind": "order_detail", "step_id": "s1", "order": {
        "orderNo": "SG1", "status": "已完成", "items": [{"productName": "耳机", "spec": "默认", "quantity": 2}],
    }}
    from app.graph1.ui_actions import normalize_ui_action
    from app.graph1.ui_actions import gate_ui_action
    action = normalize_ui_action({"action": "order_reorder", "params": {"orderNo": "SG1"}})
    gated = gate_ui_action(action, [order_ev])
    s = uw.build_confirmation_summary(gated, [order_ev])
    assert "再次加入购物车" in s["text"] and "耳机" in s["text"] and "× 2" in s["text"], s
    cart_ev = {"kind": "cart", "step_id": "s1", "cart": {"items": [
        {"id": 1, "productId": 2, "name": "耳机", "spec": "默认", "quantity": 1, "selected": True},
        {"id": 2, "productId": 3, "name": "手机", "spec": "标准版", "quantity": 1, "selected": True},
    ]}}
    sel = normalize_ui_action({"action": "cart_delete_selected", "params": {}})
    g = gate_ui_action(sel, [cart_ev])
    s = uw.build_confirmation_summary(g, [cart_ev])
    assert "2 件" in s["text"] and "耳机" in s["text"] and "手机" in s["text"], s
    print("OK 确认摘要：再次购买/删除选中商品等只读 evidence 生成可读业务摘要")


def main():
    check_direct_write_coupon()
    check_direct_write_failure_answer_guard()
    check_stream_write_failure_never_exposes_success()
    check_confirm_order_cancel_approve()
    check_confirm_reject_and_direct_gate()
    check_confirm_after_sale_return_guard()
    check_stream_approval_protocol()
    check_confirmation_summary_helpers()
    print("UI action 写执行/确认卡片/SSE 自检全部通过")


if __name__ == "__main__":
    main()
