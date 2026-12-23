# -*- coding: utf-8 -*-
"""Agent 写动作执行器（Tier A 直写 + Tier B 二次确认后写）。

原则：
- 只执行注册表中 execution 为 agent_write_direct / agent_write_confirm 的动作；
- 所有写请求打到 Java /internal/agent/writes/{action}，由 Java 业务 Service 校验状态/归属/库存等，
  Python 不直连数据库；
- 每次写使用 action_id 作为 Idempotency-Key，Java 侧幂等记录与业务动作同事务；
- 返回 write_result 供 responder 依据真实结果回答（失败/不确定不得声称成功）；
- confirmation_summary 用只读 evidence 生成给用户的确认摘要（Tier B 审批卡片）。
"""
from __future__ import annotations

import json
import uuid

from app.graph1.ui_action_gates import (
    _address_for,
    _addresses,
    _cart_item_selected,
    _cart_items,
    _detail_product,
    _favorites_products,
    _first,
    _order_for,
    _pid,
)
from app.graph1.ui_action_registry import get_spec
from app.tools import _internal_agent_write_request


def _ticket(evidence: list[dict], ticket_no: str) -> dict | None:
    ev = _first(evidence, "after_sale_detail")
    ticket = (ev or {}).get("after_sale") if isinstance(ev, dict) else None
    if isinstance(ticket, dict) and str(ticket.get("ticketNo") or "") == str(ticket_no):
        return ticket
    return None


def _order(evidence: list[dict], params: dict) -> dict | None:
    return _order_for(evidence, str(params.get("orderNo") or ""))


def _product_name(evidence: list[dict], product_id: int | None = None) -> str:
    detail = _detail_product(evidence)
    if detail and (product_id is None or str(detail.get("product_id")) == str(product_id)):
        if detail.get("name"):
            return str(detail["name"])
    for p in _favorites_products(evidence) or []:
        if isinstance(p, dict) and (product_id is None or _pid(p) == str(product_id)):
            return str(p.get("name") or p.get("productName") or "")
    return ""


def _cart_item(evidence: list[dict], params: dict) -> dict | None:
    items = _cart_items(evidence) or []
    target_id = params.get("cartItemId")
    if target_id is not None:
        for it in items:
            if isinstance(it, dict) and str(it.get("id", it.get("cartItemId"))) == str(target_id):
                return it
    for it in items:
        if not isinstance(it, dict):
            continue
        if params.get("productId") is not None and _pid(it) != str(params["productId"]):
            continue
        if params.get("spec") is not None and str(it.get("spec") or "") != str(params["spec"]):
            continue
        return it
    return None


def _cart_item_label(it: dict | None) -> str:
    if not isinstance(it, dict):
        return "购物车商品"
    name = it.get("name") or it.get("productName") or f"商品 {_pid(it)}"
    spec = it.get("spec") or ""
    qty = it.get("quantity", it.get("qty", ""))
    tail = f"（{spec}）" if spec else ""
    return f"{name}{tail}" + (f" × {qty}" if qty not in ("", None) else "")


def _address_label(a: dict | None) -> str:
    if not isinstance(a, dict):
        return "收货地址"
    return f"{a.get('name') or ''}，{a.get('region') or ''} {a.get('detail') or ''}".strip("，")


def build_confirmation_summary(action: dict, evidence: list[dict]) -> dict:
    """生成 Tier B 操作确认摘要（纯只读 evidence + action params，不调用 LLM/写接口）。"""
    name = str(action.get("action") or "")
    params = action.get("params") or {}
    spec = get_spec(name, include_disabled=True)
    title = spec.title if spec else "确认操作"
    lines: list[str] = []

    if name == "order_cancel":
        order = _order(evidence, params)
        lines.append(f"订单号：{params.get('orderNo')}")
        if order:
            lines.append(f"当前状态：{order.get('status') or '未知'}")
            items = order.get("items") or []
            if items:
                lines.append("订单商品：" + "；".join(
                    f"{it.get('productName') or it.get('name') or '商品'}（{it.get('spec') or ''}） × {it.get('quantity', it.get('qty', ''))}"
                    for it in items if isinstance(it, dict)
                ))
        lines.append("影响：取消后订单不可恢复，占用的库存/优惠券将按 Java 订单取消规则释放。")
    elif name == "order_reorder":
        order = _order(evidence, params)
        lines.append(f"订单号：{params.get('orderNo')}")
        if order:
            lines.append(f"当前状态：{order.get('status') or '未知'}")
            items = order.get("items") or []
            if items:
                lines.append("将再次加入购物车的商品：" + "；".join(
                    f"{it.get('productName') or it.get('name') or '商品'}（{it.get('spec') or ''}） × {it.get('quantity', it.get('qty', ''))}"
                    for it in items if isinstance(it, dict)
                ))
        lines.append("说明：仅加入购物车，不会自动生成订单或扣款。")
    elif name == "after_sale_cancel":
        ticket = _ticket(evidence, str(params.get("ticketNo") or "")) or {}
        lines.append(f"售后单号：{params.get('ticketNo')}")
        lines.append(f"关联订单：{ticket.get('orderNo') or '—'}；类型：{ticket.get('afterSaleType') or '—'}；当前状态：{ticket.get('status') or '未知'}")
        lines.append("影响：取消后该售后申请关闭，是否可再次申请以订单状态与售后政策为准。")
    elif name == "after_sale_return":
        ticket = _ticket(evidence, str(params.get("ticketNo") or "")) or {}
        lines.append(f"售后单号：{params.get('ticketNo')}")
        lines.append(f"关联订单：{ticket.get('orderNo') or '—'}；类型：{ticket.get('afterSaleType') or '—'}；当前状态：{ticket.get('status') or '未知'}")
        lines.append(f"退货物流公司：{params.get('returnCompany')}")
        lines.append(f"退货物流单号：{params.get('returnTrackingNo')}")
        lines.append("影响：提交后售后进入退货处理流程，请确认物流信息准确。")
    elif name in ("address_delete", "address_set_default"):
        target = _address_for(_addresses(evidence) or [], params.get("addressId"))
        lines.append(f"收货人：{target.get('name') if target else '—'}")
        lines.append(f"地址：{target.get('region') or ''} {target.get('detail') or ''}".strip())
        lines.append(f"地址 ID：{params.get('addressId')}")
        if name == "address_delete":
            lines.append("影响：删除后不可恢复；如该地址为默认地址，不影响已下订单的地址快照。")
        else:
            lines.append("影响：设为默认地址后，结算页会优先使用该地址。")
    elif name == "cart_remove":
        item = _cart_item(evidence, params)
        lines.append(f"将删除的购物车商品：{_cart_item_label(item)}")
        lines.append("影响：删除后需重新加入购物车。")
    elif name == "cart_delete_selected":
        items = _cart_items(evidence) or []
        ids = {str(x) for x in (params.get("cartItemIds") or [])}
        selected = [
            it for it in items
            if isinstance(it, dict)
            and (str(it.get("id", it.get("cartItemId"))) in ids if ids else _cart_item_selected(it))
        ]
        lines.append(f"将删除购物车中已选中的 {len(selected)} 件商品：")
        for it in selected:
            lines.append(f"  - {_cart_item_label(it)}")
        lines.append("影响：删除后需重新加入购物车。")
    else:
        lines.append(spec.description if spec else "请确认是否执行该操作。")

    text = f"{title}\n" + "\n".join(lines)
    return {"title": title, "lines": lines, "text": text}


def _success_summary(name: str, action: dict, evidence: list[dict], data: dict) -> str:
    params = action.get("params") or {}
    if name == "favorite_add":
        pname = _product_name(evidence, params.get("productId"))
        return f"已收藏商品{('「' + pname + '」') if pname else ''}。"
    if name == "favorite_remove":
        pname = _product_name(evidence, params.get("productId"))
        return f"已取消收藏商品{('「' + pname + '」') if pname else ''}。"
    if name == "coupon_claim":
        coupon = data.get("coupon") if isinstance(data, dict) else {}
        title = (coupon or {}).get("title") or params.get("couponTitle") or ""
        if isinstance(data, dict) and data.get("alreadyOwned"):
            return f"您已领取过优惠券{('「' + title + '」') if title else ''}，无需重复领取。"
        return f"已领取优惠券{('「' + title + '」') if title else ''}。"
    if name == "cart_add":
        pname = _product_name(evidence, params.get("productId"))
        qty = params.get("quantity") or 1
        return f"已将{('「' + pname + '」') if pname else '商品'} × {qty} 加入购物车。"
    if name == "cart_update_quantity":
        item = _cart_item(evidence, params)
        return f"已将购物车商品 {_cart_item_label(item)} 的数量改为 {params.get('quantity')}。"
    if name == "cart_set_selected":
        item = _cart_item(evidence, params)
        state = "勾选" if params.get("selected") else "取消勾选"
        return f"已将购物车商品 {_cart_item_label(item)} {state}。"
    if name == "cart_select_all":
        state = "全选" if params.get("selected") else "取消全选"
        return f"已{state}购物车商品。"
    if name == "cart_remove":
        item = _cart_item(evidence, params)
        return f"已从购物车删除商品 {_cart_item_label(item)}。"
    if name == "cart_delete_selected":
        ids = params.get("cartItemIds") or []
        return f"已从购物车删除选中的 {len(ids)} 件商品。"
    if name == "review_useful":
        cnt = data.get("usefulCount") if isinstance(data, dict) else None
        suffix = f"，当前有用数 {cnt}" if cnt is not None else ""
        return f"已将该评价标记为有用{suffix}。"
    if name == "order_cancel":
        return f"订单 {params.get('orderNo')} 已取消。"
    if name == "order_reorder":
        return f"已将订单 {params.get('orderNo')} 的商品再次加入购物车。"
    if name == "after_sale_cancel":
        return f"售后单 {params.get('ticketNo')} 已取消。"
    if name == "after_sale_return":
        return (f"售后单 {params.get('ticketNo')} 的退货物流已提交："
                f"{params.get('returnCompany')} {params.get('returnTrackingNo')}。")
    if name == "address_delete":
        target = _address_for(_addresses(evidence) or [], params.get("addressId"))
        return f"已删除收货地址（{_address_label(target)}）。"
    if name == "address_set_default":
        target = _address_for(_addresses(evidence) or [], params.get("addressId"))
        return f"已将收货地址（{_address_label(target)}）设为默认。"
    return "操作已完成。"


def _post_evidence(name: str, action: dict, data: dict) -> list[dict]:
    if name not in ("after_sale_cancel", "after_sale_return"):
        return []
    ticket = (data or {}).get("ticket") if isinstance(data, dict) else None
    if not isinstance(ticket, dict):
        return []
    return [{
        "step_id": "write",
        "tool": f"write:{name}",
        "kind": "after_sale_detail",
        "after_sale": ticket,
    }]


async def _call_write(action_name: str, body: dict, idempotency_key: str):
    return await _internal_agent_write_request(action_name, body, idempotency_key)


async def _handle(action: dict, evidence: list[dict], idem: str, body: dict) -> dict:
    name = action["action"]
    data, err = await _call_write(name, body, idem)
    if err is not None:
        return {
            "ok": False,
            "action": name,
            "error_code": err.get("error_code") or "upstream_error",
            "message": err.get("message") or "操作未完成",
            "uncertain": bool(err.get("uncertain")),
            "data": None,
        }
    return {
        "ok": True,
        "action": name,
        "data": data if isinstance(data, dict) else {},
        "summary": _success_summary(name, action, evidence, data if isinstance(data, dict) else {}),
        "post_evidence": _post_evidence(name, action, data if isinstance(data, dict) else {}),
    }


async def _write_favorite(action, evidence, idem, favorite: bool):
    body = {"productId": action["params"]["productId"], "favorite": favorite}
    return await _handle(action, evidence, idem, body)


async def _write_coupon(action, evidence, idem):
    return await _handle(action, evidence, idem, {"couponTemplateId": action["params"]["couponTemplateId"]})


async def _write_cart_add(action, evidence, idem):
    p = action["params"]
    body = {"productId": p["productId"], "quantity": int(p.get("quantity") or 1)}
    if p.get("spec"):
        body["spec"] = p["spec"]
    return await _handle(action, evidence, idem, body)


async def _write_cart_quantity(action, evidence, idem):
    p = action["params"]
    return await _handle(action, evidence, idem, {"cartItemId": p["cartItemId"], "quantity": p["quantity"]})


async def _write_cart_selected(action, evidence, idem):
    p = action["params"]
    return await _handle(action, evidence, idem, {"cartItemId": p["cartItemId"], "selected": p["selected"]})


async def _write_cart_select_all(action, evidence, idem):
    return await _handle(action, evidence, idem, {"selected": action["params"]["selected"]})


async def _write_cart_remove(action, evidence, idem):
    return await _handle(action, evidence, idem, {"cartItemId": action["params"]["cartItemId"]})


async def _write_cart_delete_selected(action, evidence, idem):
    return await _handle(action, evidence, idem, {"cartItemIds": action["params"]["cartItemIds"]})


async def _write_review_useful(action, evidence, idem):
    return await _handle(action, evidence, idem, {"reviewId": action["params"]["reviewId"]})


async def _write_order_cancel(action, evidence, idem):
    return await _handle(action, evidence, idem, {"orderNo": action["params"]["orderNo"]})


async def _write_order_reorder(action, evidence, idem):
    return await _handle(action, evidence, idem, {"orderNo": action["params"]["orderNo"]})


async def _write_after_sale_cancel(action, evidence, idem):
    return await _handle(action, evidence, idem, {"ticketNo": action["params"]["ticketNo"]})


async def _write_after_sale_return(action, evidence, idem):
    p = action["params"]
    body = {
        "ticketNo": p["ticketNo"],
        "returnCompany": p["returnCompany"],
        "returnTrackingNo": p["returnTrackingNo"],
    }
    return await _handle(action, evidence, idem, body)


async def _write_address_delete(action, evidence, idem):
    return await _handle(action, evidence, idem, {"addressId": action["params"]["addressId"]})


async def _write_address_set_default(action, evidence, idem):
    return await _handle(action, evidence, idem, {"addressId": action["params"]["addressId"]})


WRITE_HANDLERS = {
    "favorite_add": lambda a, e, i: _write_favorite(a, e, i, True),
    "favorite_remove": lambda a, e, i: _write_favorite(a, e, i, False),
    "coupon_claim": _write_coupon,
    "cart_add": _write_cart_add,
    "cart_update_quantity": _write_cart_quantity,
    "cart_set_selected": _write_cart_selected,
    "cart_select_all": _write_cart_select_all,
    "cart_remove": _write_cart_remove,
    "cart_delete_selected": _write_cart_delete_selected,
    "review_useful": _write_review_useful,
    "order_cancel": _write_order_cancel,
    "order_reorder": _write_order_reorder,
    "after_sale_cancel": _write_after_sale_cancel,
    "after_sale_return": _write_after_sale_return,
    "address_delete": _write_address_delete,
    "address_set_default": _write_address_set_default,
}


async def execute_write_action(action: dict, evidence: list[dict]) -> dict:
    """执行已通过 verify_evidence 门禁的写动作，返回结构化 write_result。"""
    name = str(action.get("action") or "")
    spec = get_spec(name, include_disabled=False)
    if spec is None or spec.execution not in ("agent_write_direct", "agent_write_confirm"):
        return {
            "ok": False, "action": name, "error_code": "not_write_action",
            "message": "该动作不支持 Agent 写入", "uncertain": False, "data": None,
        }
    handler = WRITE_HANDLERS.get(spec.write_handler or name)
    if handler is None:
        return {
            "ok": False, "action": name, "error_code": "write_handler_missing",
            "message": "该写动作尚未接入执行器", "uncertain": False, "data": None,
        }
    idem = str(action.get("action_id") or uuid.uuid4().hex)
    try:
        result = await handler(action, evidence or [], idem)
    except Exception as e:
        from app.logging import log

        log.exception("agent_write handler exception action=%s", name)
        result = {
            "ok": False,
            "action": name,
            "error_code": "internal_error",
            "message": "写操作执行异常，结果暂不确定，请稍后刷新确认",
            "uncertain": True,
            "data": None,
        }
    result.setdefault("action", name)
    result["action_id"] = idem
    result["execution"] = spec.execution
    result["risk_level"] = spec.risk_level
    result["card"] = action.get("card") or {}
    if not result.get("ok"):
        base = result.get("message") or "操作未完成"
        result["summary"] = ("操作结果暂不确定：" if result.get("uncertain") else "操作未完成：") + base
    return result
