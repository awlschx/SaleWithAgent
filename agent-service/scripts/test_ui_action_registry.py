# -*- coding: utf-8 -*-
"""UI 卡片注册表 + 全量 UI 写入口 + 分级执行/门禁自检。"""
import json
import os
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "scripts"))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

import test_after_sale_policy as th  # noqa: E402
from app.graph1.intent import Intent  # noqa: E402
from app.graph1.plan import Plan  # noqa: E402
from app.graph1.ui_action_answer_guard import ui_action_answer_problems  # noqa: E402
from app.graph1.ui_action_registry import (  # noqa: E402
    REGISTRY_VERSION, UI_ACTIONS, all_specs, enabled_specs, render_planner_action_catalog,
    render_planner_prompt, registry_summary,
)
from app.graph1.ui_actions import UiActionProposal, gate_ui_action, normalize_ui_action  # noqa: E402
from app.prompts.system import (  # noqa: E402
    PARSER_PROMPT_VER, PLANNER_PROMPT, PLANNER_PROMPT_VER, RESPONDER_PROMPT_VER,
)


def _action(action, **params):
    return normalize_ui_action({"action": action, "params": params})


def _ev(kind, **fields):
    d = {"kind": kind, "step_id": "s1"}
    d.update(fields)
    return d


def _required_params_for_shape(action):
    return {
        "order_cancel": {"orderNo": "SG1"}, "order_pay": {"orderNo": "SG1"},
        "order_receive": {"orderNo": "SG1"}, "order_reorder": {"orderNo": "SG1"},
        "order_review": {"orderNo": "SG1"}, "after_sale_apply": {"orderNo": "SG1"},
        "after_sale_cancel": {"ticketNo": "AS202612220001"},
        "after_sale_return": {"ticketNo": "AS202612220001", "returnCompany": "顺丰", "returnTrackingNo": "SF123456"},
        "address_delete": {"addressId": 1}, "address_set_default": {"addressId": 1},
        "cart_add": {"productId": 1}, "cart_update_quantity": {"productTitle": "耳机", "quantity": 2},
        "cart_set_selected": {"productTitle": "耳机", "selected": True},
        "cart_select_all": {"selected": True}, "cart_remove": {"productTitle": "耳机"},
        "cart_delete_selected": {}, "review_useful": {"reviewId": 1},
        "coupon_claim": {"couponTemplateId": 1}, "favorite_add": {"productId": 1},
        "favorite_remove": {"productId": 1},
    }.get(action, {})


def check_registry_shape():
    summary = registry_summary()
    assert summary["version"] == REGISTRY_VERSION
    assert summary["total"] == 28 and summary["enabled"] == 27, summary
    assert summary["disabled"] == ["buy_now"]
    assert len(summary["execution"]["agent_write_direct"]) == 8
    assert len(summary["execution"]["agent_write_confirm"]) == 8
    assert len(summary["execution"]["ui_handoff"]) == 11
    assert len(UI_ACTIONS) == len(all_specs()) == 28
    for spec in all_specs():
        assert spec.title and spec.description and spec.button_text, spec.action
        assert spec.gate, spec.action
        if spec.execution == "ui_handoff":
            assert spec.frontend_handler, spec.action
            assert spec.write_handler is None
        else:
            assert spec.write_handler, spec.action
            assert spec.frontend_handler is None
        for ps in spec.params.values():
            if ps.enum_aliases:
                assert ps.enum, (spec.action, ps)
        for pattern in spec.forbidden_claims:
            re.compile(pattern)
    for spec in enabled_specs():
        raw = {"action": spec.action, "params": _required_params_for_shape(spec.action)}
        a = normalize_ui_action(raw)
        assert a["action"] == spec.action
        assert a["execution"] == spec.execution and a["risk_level"] == spec.risk_level
        assert a["card"] == {"title": spec.title, "description": spec.description, "buttonText": spec.button_text}
        assert a["requires_user_confirm"] is (spec.execution != "agent_write_direct")
        assert a.get("action_id")
        if spec.execution == "agent_write_direct":
            assert "cartItemId" not in a["params"]
    # 内部参数不可由 planner 注入，但可由 gate 补全
    a = normalize_ui_action({"action": "cart_select_all", "params": {"selected": True, "cartItemId": 999}})
    assert a["params"] == {"selected": True}, a
    try:
        normalize_ui_action({"action": "buy_now", "params": {"productId": 1}})
        raise AssertionError("buy_now 应保持未开放")
    except ValueError as e:
        assert "未开放" in str(e)
    try:
        normalize_ui_action({"action": "cart_update_quantity", "params": {"productTitle": "耳机"}})
        raise AssertionError("缺 quantity 应校验失败")
    except ValueError:
        pass
    try:
        normalize_ui_action({"action": "after_sale_return", "params": {"ticketNo": "AS1", "returnCompany": "顺丰"}})
        raise AssertionError("缺 returnTrackingNo 应校验失败")
    except ValueError:
        pass
    print("OK 注册表契约：28 张卡片（8 直写 / 8 确认后写 / 11 UI 交接 / buy_now 关闭）、内部参数不暴露给 planner")


def check_planner_catalog():
    assert PARSER_PROMPT_VER == "parser_v8"
    assert PLANNER_PROMPT_VER == "planner_v8" and RESPONDER_PROMPT_VER == "responder_v10"
    assert "__UI_ACTION_CATALOG__" in PLANNER_PROMPT
    catalog = render_planner_action_catalog()
    prompt = render_planner_prompt()
    assert catalog and catalog in prompt and "__UI_ACTION_CATALOG__" not in prompt
    for spec in enabled_specs():
        assert f"- {spec.action}｜{spec.title}" in catalog, spec.action
        assert "执行方式：" in catalog
        for ps_name, ps in spec.params.items():
            if not ps.planner_visible:
                assert ps_name not in catalog, f"内部参数不应展示给 planner: {spec.action}.{ps_name}"
        for tool in spec.planner_tools:
            assert tool in catalog
    assert "buy_now" not in catalog
    assert "Agent 直接执行" in catalog and "先弹确认卡片" in catalog and "打开业务界面由用户最终确认" in catalog
    print("OK planner 目录由注册表生成：4 类执行方式/参数白名单/内部参数隐藏/未开放卡片不暴露")


def check_covers_all_ui_write_entries():
    covers = "\n".join(token for s in all_specs() for token in s.covers)
    required = [
        "createOrder", "cancelOrder", "payOrder", "receiveOrder", "createReview", "reorder",
        "applyAfterSale", "cancelAfterSale", "submitAfterSaleReturn", "createAddress",
        "updateAddress", "deleteAddress", "setDefaultAddress", "claimCoupon",
        "toggleFavorite", "toggleFavoriteShop", "addCartItem", "updateCartItem",
        "selectAllCart", "removeCartItem", "removeSelectedCart", "markReviewUseful",
        "submitSeckill", "submitReport", "submitFeedback", "Detail.buy",
    ]
    missing = [t for t in required if t not in covers]
    assert not missing, f"以下前端写入口未登记 covers: {missing}"
    print("OK UI 写入口覆盖盘点：全部前端写 API 有归属")


def check_frontend_handler_contract():
    candidates = [
        ROOT.parent / "src/main/resources/static/js/components/SupportView.js",
        ROOT.parent / "SalesWithAgent" / "SalesWIthAgent" / "src/main/resources/static/js/components/SupportView.js",
        Path(r"C:\SalesWithAgent\SalesWIthAgent\src\main\resources\static\js\components\SupportView.js"),
    ]
    support_view = next((p for p in candidates if p.exists()), None)
    if support_view is None:
        print("SKIP 前端 handler 契约（未找到 Java 前端仓库）")
        return
    static_js = support_view.parent.parent
    api_text = (static_js / "api.js").read_text(encoding="utf-8")
    store_text = (static_js / "store.js").read_text(encoding="utf-8")
    text = support_view.read_text(encoding="utf-8")
    assert "SUPPORT_UI_ACTION_META" not in text
    for spec in all_specs():
        if spec.execution == "ui_handoff":
            assert re.search(rf"\b{re.escape(spec.frontend_handler)}\s*\(", text), \
                f"前端缺少 UI handler: {spec.frontend_handler}"
            assert re.search(rf"['\"]{re.escape(spec.action)}['\"]", store_text), \
                f"操作完成后移除卡片的映射缺少 UI 交接 action: {spec.action}"
    assert "action.card" in text
    assert "support-approval-card" in text and "确认执行" in text and "resolveApproval" in text
    # 操作卡片完成后的收尾：API 写成功广播 → store 匹配操作并请求服务端移除 → 本地 SupportView 移除
    assert "sg:api-write-success" in api_text and "sg:api-write-success" in store_text
    assert "retireSupportCard" in api_text and "retireSupportCard" in store_text
    assert "sg:operation-card-removed" in store_text and "sg:operation-card-removed" in text
    assert "operationCards" in store_text and "openUiAction(message.uiAction, message)" in text
    assert "row.uiAction = null" in text and "row.approval = null" in text, "只移除卡片字段，不能删除 Agent 回复消息"
    assert "/card'" in api_text or "/card\"" in api_text
    print(f"OK 前端契约：UI 交接 handler 全部存在；审批卡片含确认执行/取消；写成功→卡片收尾移除链路完整")


def check_new_action_gates():
    order_ship = _ev("order_detail", order={"orderNo": "SG1", "status": "待发货", "orderType": 0, "afterSaleActive": False})
    order_done = _ev("order_detail", order={"orderNo": "SG1", "status": "已完成", "orderType": 0, "afterSaleActive": False})
    order_cancel = _ev("order_detail", order={"orderNo": "SG1", "status": "已取消", "orderType": 0, "afterSaleActive": False})
    assert gate_ui_action(_action("order_reorder", orderNo="SG1"), [order_done]) is not None
    assert gate_ui_action(_action("order_reorder", orderNo="SG1"), [order_cancel]) is not None
    assert gate_ui_action(_action("order_reorder", orderNo="SG1"), [order_ship]) is None

    addrs = [{"id": 10, "name": "张三", "region": "浙江省 杭州市", "detail": "文一路 1 号", "isDefault": True},
             {"id": 11, "name": "李四", "region": "江苏省 南京市", "detail": "中山路 2 号", "isDefault": False}]
    addr_ev = _ev("addresses", addresses=addrs)
    assert gate_ui_action(_action("address_create"), [_ev("addresses", addresses=[])]) is not None
    assert gate_ui_action(_action("address_edit"), [addr_ev]) is not None
    a = gate_ui_action(_action("address_delete", addressKeyword="李四"), [addr_ev])
    assert a is not None and a["params"]["addressId"] == 11, a
    assert gate_ui_action(_action("address_delete", addressId=99), [addr_ev]) is None
    a = gate_ui_action(_action("address_set_default", addressKeyword="南京"), [addr_ev])
    assert a is not None and a["params"]["addressId"] == 11, a
    assert gate_ui_action(_action("address_set_default", addressKeyword="张三"), [addr_ev]) is None  # 已是默认
    assert gate_ui_action(_action("address_delete"), [addr_ev]) is None  # 未指定目标

    tpl_ev = _ev("coupon_templates", coupons=[
        {"id": 3, "title": "满300减50", "minAmount": 300, "offAmount": 50},
        {"id": 4, "title": "满100减10", "minAmount": 100, "offAmount": 10},
    ])
    a = gate_ui_action(_action("coupon_claim", couponTitle="满300减50"), [tpl_ev])
    assert a is not None and a["params"] == {"couponTemplateId": 3, "couponTitle": "满300减50"}, a
    owned_ev = _ev("coupons", coupons=[{"id": 1, "templateId": 3, "used": False, "expireAt": "2099-01-01T00:00:00"}])
    assert gate_ui_action(_action("coupon_claim", couponTitle="满300减50"), [tpl_ev, owned_ev]) is None
    assert gate_ui_action(_action("coupon_claim"), [tpl_ev]) is None, "多张可领券且未指定目标必须拒绝"
    assert gate_ui_action(_action("coupon_claim", couponTitle="满"), [tpl_ev]) is None, "多张匹配必须拒绝"
    a = gate_ui_action(_action("coupon_claim"), [_ev("coupon_templates", coupons=[{"id": 3, "title": "满300减50"}])])
    assert a is not None and a["params"]["couponTemplateId"] == 3
    assert gate_ui_action(_action("coupon_claim", couponTitle="不存在的券"), [tpl_ev]) is None
    assert gate_ui_action(_action("coupon_claim"), [_ev("coupon_templates", coupons=[])]) is None

    detail_ev = _ev("detail", product_id=2, name="蓝牙耳机 Pro", fields={"stock": 5})
    assert gate_ui_action(_action("favorite_add", productId=2), [detail_ev, _ev("favorites", products=[])]) is not None
    assert gate_ui_action(_action("favorite_add", productTitle="蓝牙耳机"), [detail_ev, _ev("favorites", products=[])])["params"]["productId"] == 2
    assert gate_ui_action(_action("favorite_add", productId=2), [detail_ev, _ev("favorites", products=[{"id": 2}])]) is None
    assert gate_ui_action(_action("favorite_add", productId=2), [detail_ev]) is None
    fav_ev = _ev("favorites", products=[{"id": 2, "name": "蓝牙耳机 Pro"}, {"id": 3, "name": "手机"}])
    assert gate_ui_action(_action("favorite_remove", productTitle="蓝牙耳机"), [fav_ev])["params"]["productId"] == 2
    assert gate_ui_action(_action("favorite_remove", productId=99), [fav_ev]) is None
    assert gate_ui_action(_action("favorite_remove"), [fav_ev]) is None, "多个收藏且未指定目标必须拒绝"
    a = gate_ui_action(_action("favorite_remove"), [_ev("favorites", products=[{"id": 2, "name": "蓝牙耳机"}])])
    assert a["params"]["productId"] == 2
    assert gate_ui_action(_action("favorite_shop_remove"), [])["execution"] == "ui_handoff"

    assert gate_ui_action(_action("cart_add", productId=2), [detail_ev])["params"]["productId"] == 2
    assert gate_ui_action(_action("cart_add", productTitle="蓝牙耳机"), [detail_ev])["params"]["quantity"] == 1
    assert gate_ui_action(_action("cart_add", productId=2), [_ev("detail", product_id=2, fields={"stock": 0})]) is None
    assert gate_ui_action(_action("cart_add", productId=2), [_ev("detail", product_id=9, fields={"stock": 3})]) is None
    cart_ev = _ev("cart", cart={"items": [
        {"id": 101, "productId": 2, "name": "蓝牙耳机 Pro", "spec": "黑色 / M", "quantity": 1, "selected": True},
        {"id": 102, "productId": 3, "name": "手机", "spec": "标准版", "quantity": 1, "selected": False},
    ]})
    a = gate_ui_action(_action("cart_update_quantity", productTitle="耳机", quantity=3), [cart_ev])
    assert a["params"]["cartItemId"] == 101 and a["params"]["quantity"] == 3, a
    assert gate_ui_action(_action("cart_update_quantity", productTitle="手机", selected=None, quantity=2), [cart_ev])["params"]["cartItemId"] == 102
    assert gate_ui_action(_action("cart_update_quantity", quantity=2), [cart_ev]) is None, "多个购物车行未指定目标必须拒绝"
    a = gate_ui_action(_action("cart_set_selected", productId=2, selected=False), [cart_ev])
    assert a["params"]["cartItemId"] == 101 and a["params"]["selected"] is False
    assert gate_ui_action(_action("cart_select_all", selected=True), [cart_ev]) is not None
    a = gate_ui_action(_action("cart_remove", productTitle="手机"), [cart_ev])
    assert a["params"]["cartItemId"] == 102 and a["execution"] == "agent_write_confirm"
    a = gate_ui_action(_action("cart_delete_selected"), [cart_ev])
    assert a["params"]["cartItemIds"] == [101] and a["execution"] == "agent_write_confirm", a
    assert gate_ui_action(_action("cart_delete_selected"), [_ev("cart", cart={"items": [{"id": 1, "selected": False}]})]) is None
    assert gate_ui_action(_action("cart_select_all", selected=True), [_ev("cart", cart={"items": []})]) is None

    rev_ev = _ev("review_excerpts", product_id=5, reviews=[{"id": 9, "rating": 5}, {"id": 10, "rating": 4}])
    a = gate_ui_action(_action("review_useful", reviewId=9), [rev_ev])
    assert a["params"]["productId"] == 5 and a["params"]["reviewId"] == 9 and a["execution"] == "agent_write_direct", a
    assert gate_ui_action(_action("review_useful", reviewIndex=2), [rev_ev])["params"]["reviewId"] == 10
    assert gate_ui_action(_action("review_useful"), [rev_ev]) is None, "多条评价未指定目标必须拒绝"
    a = gate_ui_action(_action("review_useful"), [_ev("review_excerpts", product_id=5, reviews=[{"id": 9}])])
    assert a["params"]["reviewId"] == 9
    assert gate_ui_action(_action("review_useful", reviewId=99), [rev_ev]) is None
    assert gate_ui_action(_action("review_useful"), []) is None

    pre_ev = _ev("after_sale_precheck", decision="eligible", items_valid=True, facts_used={
        "order_no": "SG1", "after_sale_type": "REFUND_ONLY",
    })
    a = gate_ui_action(_action("after_sale_apply", orderNo="SG1"), [pre_ev])
    assert a is not None and a["params"]["afterSaleType"] == "REFUND_ONLY"
    ticket_ev = _ev("after_sale_detail", after_sale={
        "ticketNo": "AS202612220001", "orderNo": "SG1", "status": "APPROVED",
        "afterSaleType": "RETURN_REFUND", "refundAmount": 10,
    })
    a = gate_ui_action(_action("after_sale_return", ticketNo="AS202612220001", returnCompany="顺丰", returnTrackingNo="SF123456"), [ticket_ev])
    assert a is not None and a["execution"] == "agent_write_confirm", a
    assert gate_ui_action(_action("after_sale_return", ticketNo="AS202612220001", returnCompany="顺丰", returnTrackingNo="SF123456"),
                          [_ev("after_sale_detail", after_sale={"ticketNo": "AS202612220001", "status": "APPROVED", "afterSaleType": "REFUND_ONLY"})]) is None

    for name in ("seckill_join", "help_report", "help_feedback", "favorite_shop_remove"):
        a = gate_ui_action(_action(name), [])
        assert a is not None and a["action"] == name and a["execution"] == "ui_handoff"
    print("OK 分级门禁：直写(优惠券/收藏/购物车增改勾选/评价有用) + 确认后写(取消/再次购买/售后/地址/购物车删除) + UI 交接")


def check_answer_guard_registry():
    for action, bad, good in (
        ("coupon_claim", "已为您领取成功，请到我的优惠券查看。", "请点击下方操作卡片打开领券中心，由您在页面点击“立即领取”。"),
        ("cart_add", "已加入购物车。", "请点击下方操作卡片打开商品详情，核对规格后由您点击“加入购物车”。"),
        ("review_useful", "已点有用。", "请点击下方操作卡片打开商品评价，由您点击“有用”。"),
        ("seckill_join", "抢购成功，请尽快支付。", "请点击下方操作卡片打开限时秒杀页，由您选择地址并点击“立即抢购”。"),
    ):
        st = {"ui_action": _action(action)}
        assert ui_action_answer_problems(good, st) == [], (action, ui_action_answer_problems(good, st))
        assert ui_action_answer_problems(bad, st), (action, bad)
    st = {"ui_action": _action("favorite_remove", productId=2)}
    assert ui_action_answer_problems("该商品当前已收藏，请点击下方操作卡片打开收藏夹，由您点击“取消收藏”。", st) == []
    assert ui_action_answer_problems("已取消收藏，请刷新查看。", st)
    # 失败/不确定写入不得声称成功
    from app.graph1.ui_action_answer_guard import write_result_answer_problems
    fail_state = {"write_result": {"ok": False, "action": "favorite_add", "uncertain": False,
                                   "summary": "操作未完成：商品不存在", "message": "商品不存在"}}
    assert write_result_answer_problems("收藏失败，商品不存在。", fail_state) == []
    assert write_result_answer_problems("已成功收藏该商品。", fail_state)
    uncertain_state = {"write_result": {"ok": False, "action": "order_cancel", "uncertain": True,
                                        "message": "超时", "summary": "操作结果暂不确定"}}
    assert write_result_answer_problems("订单取消操作结果暂不确定，请稍后刷新确认是否已取消。", uncertain_state) == []
    assert write_result_answer_problems("订单已取消。", uncertain_state)
    assert write_result_answer_problems("操作超时。", uncertain_state)  # 缺少不确定指引
    ok_state = {"write_result": {"ok": True, "action": "favorite_add", "summary": "已收藏"}}
    assert write_result_answer_problems("已收藏该商品。", ok_state) == []
    print("OK 回答硬校验：UI 交接按注册表 forbidden_claims；写结果失败/不确定不得声称成功")


def check_graph_ui_handoff_and_open_page():
    # UI 交接型（表单）仍走 responder，不下发写执行
    out, _, _, _ = th.run_graph(
        intent=Intent(goal="favorite", normalized_query="管理收藏店铺"),
        plan=Plan(steps=[], ui_action=UiActionProposal(action="favorite_shop_remove", params={})),
        answer="请点击下方操作卡片打开收藏的店铺列表，由您选择店铺并点击“取消收藏”。",
        fakes={}, user_message="我想取消收藏一个之前收藏的店铺",
    )
    assert out["final_status"] == "SENT", out
    assert out["ui_action"]["action"] == "favorite_shop_remove"
    assert out["ui_action"]["execution"] == "ui_handoff"
    out, _, _, _ = th.run_graph(
        intent=Intent(goal="order", normalized_query="取消订单"),
        plan=Plan(steps=[], ui_action=UiActionProposal(action="order_cancel", params={"orderNo": "SG1"})),
        answer="请补充订单信息。",
        fakes={}, user_message="帮我取消订单 SG1",
    )
    assert out["final_status"] != "SENT" or not out.get("ui_action"), out
    print("OK graph1 纯页面 UI 交接与空证据确认写卡门禁")


def check_parser_management_postprocess():
    intent = Intent(
        goal="favorite", normalized_query="取消收藏店铺",
        clarification={"needed": True, "question": "您能告诉我具体是哪家店铺吗？", "missing": ["reference"]},
    )
    out, planner, _, _ = th.run_graph(
        intent=intent,
        plan=Plan(steps=[], ui_action=UiActionProposal(action="favorite_shop_remove", params={})),
        answer="请点击下方操作卡片打开收藏的店铺列表，由您选择店铺并点击“取消收藏”。",
        fakes={}, user_message="我想取消收藏之前收藏的一个店铺",
    )
    assert out["final_status"] == "SENT", out
    assert out["ui_action"]["action"] == "favorite_shop_remove"
    assert planner.calls
    print("OK parser 管理页写操作放行：收藏店铺管理仍由 UI 交接")


def main():
    check_registry_shape()
    check_planner_catalog()
    check_covers_all_ui_write_entries()
    check_frontend_handler_contract()
    check_new_action_gates()
    check_answer_guard_registry()
    check_graph_ui_handoff_and_open_page()
    check_parser_management_postprocess()
    print("UI action 注册表/全量 UI 写入口自检全部通过")


if __name__ == "__main__":
    main()
