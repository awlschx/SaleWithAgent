# -*- coding: utf-8 -*-
"""UI 交接自检：动作 schema / 证据门禁 / 图链路 / 回答硬校验 / SSE done 透传。

本文件聚焦 UI 交接（打开业务界面由用户最终确认）；Tier A 直写 / Tier B 二次确认见 test_ui_action_writes.py。
"""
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

import test_after_sale_policy as th  # noqa: E402
import test_sse as ts  # noqa: E402
from app.graph1.intent import Intent  # noqa: E402
from app.graph1.plan import Plan, PlanStep  # noqa: E402
from app.graph1.ui_action_answer_guard import ui_action_answer_problems  # noqa: E402
from app.graph1.ui_actions import UiActionProposal, gate_ui_action, normalize_ui_action  # noqa: E402
from app.prompts.system import PLANNER_PROMPT_VER, RESPONDER_PROMPT_VER  # noqa: E402
from app import tools  # noqa: E402


def _action(action, **params):
    raw = {"action": action}
    raw.update(params)
    return normalize_ui_action(raw)


def _evidence(kind, **fields):
    d = {"kind": kind, "step_id": "s1"}
    d.update(fields)
    return d


def check_schema_and_normalize():
    assert PLANNER_PROMPT_VER == "planner_v8" and RESPONDER_PROMPT_VER == "responder_v10"
    a = normalize_ui_action({
        "action": "after_sale_apply", "order_no": "SG202612210001",
        "after_sale_type": "仅退款", "items": [{"product_id": 2, "spec": "默认", "quantity": 1}],
    })
    assert a["action"] == "after_sale_apply" and a["requires_user_confirm"] is True
    assert a["params"] == {
        "orderNo": "SG202612210001", "afterSaleType": "REFUND_ONLY",
        "items": [{"quantity": 1, "productId": 2, "spec": "默认"}],
    }, a
    assert normalize_ui_action(None) is None
    assert normalize_ui_action({}) is None
    # 参数校验：缺必填 / 非法类型 / 非法单号
    for bad in (
        {"action": "order_cancel"},
        {"action": "after_sale_apply"},
        {"action": "after_sale_cancel"},
        {"action": "order_pay", "order_no": "bad/../id"},
        {"action": "after_sale_apply", "order_no": "SG1", "after_sale_type": "EXCHANGE"},
        {"action": "cart_checkout", "unknown": 1, "address_id": -1},
    ):
        try:
            normalize_ui_action(bad)
            if bad.get("action") != "cart_checkout":
                raise AssertionError(f"应校验失败: {bad}")
        except ValueError:
            pass
    p = UiActionProposal(action="order_pay", order_no="SG1")
    assert p.to_action()["params"] == {"orderNo": "SG1"}
    print("OK UI action schema：9 类动作、snake→camel 归一、必填/格式校验、requires_user_confirm")


def check_gating():
    order_pending_ship = {
        "orderNo": "SG1", "status": "待发货", "orderType": 0,
        "afterSaleActive": False, "items": [{"productId": 2, "spec": "默认", "reviewed": False}],
    }
    order_ev = _evidence("order_detail", order=order_pending_ship)
    assert gate_ui_action(_action("order_cancel", order_no="SG1"), [order_ev]) is not None
    # 进行中售后/秒杀/状态不允许/无证据 → 拒绝
    for order in (
        {**order_pending_ship, "afterSaleActive": True},
        {**order_pending_ship, "orderType": 1},
        {**order_pending_ship, "status": "已完成"},
    ):
        assert gate_ui_action(_action("order_cancel", order_no="SG1"),
                             [_evidence("order_detail", order=order)]) is None
    assert gate_ui_action(_action("order_cancel", order_no="SG1"), []) is None
    assert gate_ui_action(_action("order_cancel", order_no="SGOTHER"), [order_ev]) is None

    assert gate_ui_action(_action("order_pay", order_no="SG1"),
                          [_evidence("order_detail", order={**order_pending_ship, "status": "待支付"})]) is not None
    assert gate_ui_action(_action("order_pay", order_no="SG1"), [order_ev]) is None
    assert gate_ui_action(_action("order_receive", order_no="SG1"),
                          [_evidence("order_detail", order={**order_pending_ship, "status": "待收货"})]) is not None
    assert gate_ui_action(_action("order_receive", order_no="SG1"),
                          [_evidence("order_detail", order={**order_pending_ship, "status": "待收货", "afterSaleActive": True})]) is None

    done_order = {**order_pending_ship, "status": "已完成"}
    assert gate_ui_action(_action("order_review", order_no="SG1"), [_evidence("order_detail", order=done_order)]) is not None
    assert gate_ui_action(_action("order_review", order_no="SG1", product_id=2),
                          [_evidence("order_detail", order=done_order)]) is not None
    assert gate_ui_action(_action("order_review", order_no="SG1", product_id=99),
                          [_evidence("order_detail", order=done_order)]) is None
    reviewed = {**done_order, "items": [{"productId": 2, "spec": "默认", "reviewed": True}]}
    assert gate_ui_action(_action("order_review", order_no="SG1", product_id=2),
                          [_evidence("order_detail", order=reviewed)]) is None
    assert gate_ui_action(_action("order_review", order_no="SG1"), [order_ev]) is None

    cart_ev = _evidence("cart", cart={"items": [
        {"id": 1, "spec": "默认", "quantity": 1, "selected": True},
        {"id": 2, "spec": "默认", "quantity": 1, "selected": False},
    ]})
    assert gate_ui_action(_action("cart_checkout"), [cart_ev]) is not None
    assert gate_ui_action(_action("cart_checkout"), [_evidence("cart", cart={"items": []})]) is None
    assert gate_ui_action(_action("cart_checkout"), [_evidence("cart", cart={"items": [
        {"id": 1, "selected": False},
    ]})]) is None

    pre_ev = _evidence(
        "after_sale_precheck", decision="eligible", facts_used={
            "order_no": "SG1", "after_sale_type": "REFUND_ONLY",
        }, items_valid=True,
    )
    assert gate_ui_action(_action("after_sale_apply", order_no="SG1", after_sale_type="REFUND_ONLY"), [pre_ev]) is not None
    assert gate_ui_action(_action("after_sale_apply", order_no="SG1", after_sale_type="RETURN_REFUND"), [pre_ev]) is None
    assert gate_ui_action(_action("after_sale_apply", order_no="SG1", after_sale_type="REFUND_ONLY"),
                          [{**pre_ev, "decision": "ineligible"}]) is None
    assert gate_ui_action(_action("after_sale_apply", order_no="SG1", after_sale_type="REFUND_ONLY"),
                          [{**pre_ev, "items_valid": False}]) is None
    assert gate_ui_action(_action("after_sale_apply", order_no="SG1", after_sale_type="REFUND_ONLY"), []) is None

    def ticket_ev(status, typ="RETURN_REFUND"):
        return _evidence("after_sale_detail", after_sale={
            "ticketNo": "AS202612210001", "status": status, "afterSaleType": typ,
        })
    assert gate_ui_action(_action("after_sale_cancel", ticket_no="AS202612210001"),
                          [ticket_ev("PENDING_REVIEW")]) is not None
    assert gate_ui_action(_action("after_sale_cancel", ticket_no="AS202612210001"),
                          [ticket_ev("APPROVED")]) is not None
    assert gate_ui_action(_action("after_sale_cancel", ticket_no="AS202612210001"),
                          [ticket_ev("RETURNING")]) is None
    return_params = dict(ticket_no="AS202612210001", return_company="顺丰", return_tracking_no="SF123456")
    assert gate_ui_action(_action("after_sale_return", **return_params),
                          [ticket_ev("APPROVED")]) is not None
    assert gate_ui_action(_action("after_sale_return", **return_params),
                          [ticket_ev("APPROVED", "REFUND_ONLY")]) is None
    assert gate_ui_action(_action("after_sale_return", **return_params),
                          [ticket_ev("PENDING_REVIEW")]) is None
    assert gate_ui_action(_action("after_sale_cancel", ticket_no="ASOTHER"), [ticket_ev("APPROVED")]) is None

    addresses = [{"id": 10, "name": "张三", "detail": "A"}, {"id": 11, "name": "李四", "detail": "B"}]
    addr_ev = _evidence("addresses", addresses=addresses)
    assert gate_ui_action(_action("address_edit"), [addr_ev]) is not None
    assert gate_ui_action(_action("address_edit", address_id=10), [addr_ev]) is not None
    assert gate_ui_action(_action("address_edit", address_id=99), [addr_ev]) is None
    assert gate_ui_action(_action("address_edit"), []) is None
    print("OK UI action 证据门禁：下单/取消/支付/确认收货/评价/售后申请/取消售后/退货物流/地址 全覆盖")


def check_answer_guard():
    state = {"ui_action": {"action": "order_cancel", "params": {"orderNo": "SG1"}}}
    good = "订单当前可取消。请点击下方操作卡片打开订单详情，核对信息后由您在页面点击“取消订单”完成最终确认。"
    assert ui_action_answer_problems(good, state) == [], ui_action_answer_problems(good, state)
    for bad in (
        "已为您取消订单，请刷新查看。",
        "订单已取消，请刷新查看。",
        "已为您打开订单详情。",
        "请点击下方操作卡片打开订单详情。",  # 缺少“由您/最终确认”的用户确认引导
    ):
        assert ui_action_answer_problems(bad, state), bad
    assert ui_action_answer_problems("已为您取消订单", {}) == []
    assert ui_action_answer_problems("请点击下方操作卡片打开订单详情。", {}) == ["action_card_missing"]
    assert "raw_action_leak" in ui_action_answer_problems(
        "请点击下方操作卡片打开 order_cancel 界面，由您确认。", state)
    print("OK UI action 回答硬校验：禁止已完成/已打开声称、禁止泄漏内部 action、无卡片时不得假称有入口")


def _order_tool(order):
    return th.FakeTool(lambda args: tools._ok_result(order))


def check_graph_flows():
    order_no = "SG202612210001"
    order_ok = {
        "orderNo": order_no, "status": "待发货", "orderType": 0, "afterSaleActive": False,
        "items": [{"orderItemId": 1, "productId": 2, "spec": "默认", "name": "耳机", "reviewed": False}],
    }
    plan = Plan(
        steps=[PlanStep(step_id="s1", tool="get_order_detail", args={"order_no": order_no})],
        ui_action=UiActionProposal(action="order_cancel", order_no=order_no),
    )
    answer = ("订单当前为待发货，符合取消条件。请点击下方操作卡片打开订单详情，"
              "核对信息后由您在页面点击“取消订单”完成最终确认。")
    out, planner, responder, _ = th.run_graph(
        intent=Intent(goal="order", normalized_query="取消订单"),
        plan=plan, answer=answer,
        fakes={"get_order_detail": _order_tool(order_ok)},
        user_message=f"帮我取消订单 {order_no}",
    )
    # order_cancel 已升级为中风险二次确认：先 AWAITING，不直接进 responder，更不会在确认前写入
    assert out["final_status"] == "AWAITING", out
    assert out["approval"]["kind"] == "action_write" and out["approval"]["status"] == "pending"
    assert out["approval"]["action"] == "order_cancel"
    assert out["ui_action"]["action"] == "order_cancel" and out["ui_action"]["params"]["orderNo"] == order_no
    assert out["ui_action"]["execution"] == "agent_write_confirm"
    assert out["ui_action"]["requires_user_confirm"] is True
    assert planner.calls, "planner 应被调用"
    assert not responder.calls, "确认前不应进入 responder"

    # 证据不允许时：action 被门禁丢弃，回答按 evidence 解释（不 fallback）
    bad_order = {**order_ok, "status": "已完成"}
    out, _, _, _ = th.run_graph(
        intent=Intent(goal="order", normalized_query="取消订单"),
        plan=plan,
        answer="订单已完成，当前状态不支持取消订单。",
        fakes={"get_order_detail": _order_tool(bad_order)},
        user_message=f"帮我取消订单 {order_no}",
    )
    assert out["final_status"] == "SENT", out
    assert out["ui_action"] is None

    # UI 交接型回答声称已完成 → 硬校验 fallback
    out, _, _, _ = th.run_graph(
        intent=Intent(goal="favorite", normalized_query="取消收藏店铺"),
        plan=Plan(steps=[], ui_action=UiActionProposal(action="favorite_shop_remove", params={})),
        answer="已为您取消收藏该店铺，请刷新查看。",
        fakes={}, user_message="取消收藏之前收藏的一个店铺",
    )
    assert out["final_status"] == "FAILED" and out["failure_code"] == "ui_action_answer_invalid", out
    assert "操作引导信息校验异常" in out["messages"][-1].content

    # 售后申请：类型/商品行/数量随 action 下发，最终由 AfterSaleForm 用户提交
    pre_data = {
        "policy_id": "after-sale", "policy_version": "2026-12-21.2",
        "decision": "eligible", "reason_code": "PENDING_SHIP_REFUND_ELIGIBLE",
        "message": "订单当前为待发货，支持整单仅退款。", "citation": "c", "guidance": "g",
        "matched_rule_id": "AS-201", "matched_rule_title": "待发货订单可申请整单仅退款",
        "pending_rule_id": None, "missing_info": [],
        "facts_used": {
            "order_no": order_no, "order_status": "待发货", "order_type": 0,
            "receive_time": None, "paid_at": None, "after_sale_active": False,
            "hours_since_receive": None, "after_sale_type": "REFUND_ONLY", "items_requested": 1,
        },
        "items": [{"orderItemId": 1, "productId": 2, "productName": "耳机", "spec": "默认",
                   "price": 100.0, "purchasedQuantity": 1, "usedQuantity": 0,
                   "availableQuantity": 1, "requestedQuantity": 1, "refundAmount": 100.0}],
        "items_provided": True, "items_valid": True, "item_error_code": None,
        "item_error_message": None, "full_order_required": True, "full_order_auto_selected": False,
        "apply_amount": 100.0, "max_refund_amount": 100.0,
    }
    pre_tool = th.FakeTool(lambda args: tools._ok_result(pre_data))
    plan_as = Plan(
        steps=[PlanStep(step_id="s1", tool="precheck_after_sale",
                        args={"order_no": order_no, "after_sale_type": "REFUND_ONLY",
                              "items": [{"product_id": 2, "quantity": 1}]})],
        ui_action=UiActionProposal(
            action="after_sale_apply", order_no=order_no, after_sale_type="REFUND_ONLY",
            items=[{"product_id": 2, "quantity": 1}],
        ),
    )
    out, _, _, _ = th.run_graph(
        intent=Intent(goal="after_sale", normalized_query="申请售后"),
        plan=plan_as,
        answer=("售后预检通过。请点击下方操作卡片打开订单详情和售后申请弹窗，"
                "核对类型、商品行与数量后，由您在界面点击“提交售后申请”完成最终确认。"
                "以上预检结果仅供参考，最终以实际提交售后时的系统审核为准。"),
        fakes={"precheck_after_sale": pre_tool},
        user_message=f"订单 {order_no} 耳机申请仅退款一件",
    )
    assert out["final_status"] == "SENT", out
    action = out["ui_action"]
    assert action["action"] == "after_sale_apply", action
    assert action["params"]["orderNo"] == order_no and action["params"]["afterSaleType"] == "REFUND_ONLY"
    assert action["params"]["items"] == [{"quantity": 1, "productId": 2}], action
    print("OK graph1 UI action 链路：action 载入/门禁/回答硬校验/售后预选参数下发")


def check_sse_done():
    action = {"action": "order_pay", "params": {"orderNo": "SG1"}, "requires_user_confirm": True}
    events = [
        ("messages", (AIMessageChunk(content="请点击下方操作卡片打开订单详情，由您在页面点击“确认支付”。"), {})),
        ("values", {
            "messages": [HumanMessage("支付订单"), AIMessage("请点击下方操作卡片打开订单详情，由您在页面点击“确认支付”。")],
            "phase": "done", "final_status": "SENT", "ui_action": action,
        }),
    ]
    frames = asyncio.run(ts.collect(
        agent_obj=ts.FakeAgent(events), messages=[("user", "支付订单")], focus=None,
        redis=ts.FakeRedis(), key="k", turn_id=1, user_message="支付订单",
        conversation_id=1, heartbeat_s=5,
    ))
    evs = ts.parse(frames)
    done = [d for e, d in evs if e == "done"][-1]
    assert done["status"] == "SENT" and done["ui_action"] == action, done
    # FAILED 轮次不能下发 action
    events_fail = [
        ("values", {
            "messages": [HumanMessage("支付订单"), AIMessage("已为您支付")],
            "phase": "done", "final_status": "FAILED", "failure_code": "ui_action_answer_invalid", "ui_action": action,
        }),
    ]
    frames = asyncio.run(ts.collect(
        agent_obj=ts.FakeAgent(events_fail), messages=[("user", "支付订单")], focus=None,
        redis=ts.FakeRedis(), key="k", turn_id=1, user_message="支付订单",
        conversation_id=1, heartbeat_s=5,
    ))
    evs = ts.parse(frames)
    done = [d for e, d in evs if e == "done"][-1]
    assert done["status"] == "FAILED" and "ui_action" not in done, done
    print("OK SSE done：成功轮次携带 ui_action，失败轮次绝不携带")


def main():
    check_schema_and_normalize()
    check_gating()
    check_answer_guard()
    check_graph_flows()
    check_sse_done()
    print("UI action 交接自检全部通过")


if __name__ == "__main__":
    main()
