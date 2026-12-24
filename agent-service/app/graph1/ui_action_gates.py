# -*- coding: utf-8 -*-
"""UI 操作卡片 evidence 门禁函数。

约定：门禁只做确定性只读判断，可返回补全后的 params（例如从只读 evidence 补全商品 id/券 id/类型），
不调用任何写接口；返回 (None, reason) 表示不允许下发卡片，由 responder 基于 evidence 解释。
"""
from __future__ import annotations

import re
from datetime import datetime, timezone
from typing import Any


def _reject(reason: str) -> tuple[None, str]:
    return None, reason


def _ok(params: dict, **updates: Any) -> tuple[dict, str]:
    merged = dict(params)
    merged.update({k: v for k, v in updates.items() if v is not None})
    return merged, ""


def _first(evidence: list[dict], kind: str) -> dict | None:
    for e in evidence or []:
        if isinstance(e, dict) and e.get("kind") == kind:
            return e
    return None


def _all(evidence: list[dict], kind: str) -> list[dict]:
    return [e for e in (evidence or []) if isinstance(e, dict) and e.get("kind") == kind]


def _order_for(evidence: list[dict], order_no: str) -> dict | None:
    for e in _all(evidence, "order_detail"):
        order = e.get("order")
        if isinstance(order, dict) and str(order.get("orderNo") or order.get("order_no") or "") == order_no:
            return order
    return None


def _items(order: dict) -> list[dict]:
    items = order.get("items")
    return items if isinstance(items, list) else []


def _pid(item: dict) -> str:
    return str(item.get("productId", item.get("product_id", item.get("id", ""))))


def _review_id(item: dict) -> str:
    return str(item.get("id", item.get("reviewId", item.get("review_id", ""))))


def _cart_items(evidence: list[dict]) -> list[dict] | None:
    ev = _first(evidence, "cart")
    cart = (ev or {}).get("cart") if isinstance(ev, dict) else None
    items = cart.get("items") if isinstance(cart, dict) else None
    return items if isinstance(items, list) else None


def _cart_item_selected(it: dict) -> bool:
    if "selected" in it:
        return bool(it.get("selected"))
    if "on" in it:
        return bool(it.get("on"))
    return True


def _addresses(evidence: list[dict]) -> list[dict] | None:
    ev = _first(evidence, "addresses")
    addrs = (ev or {}).get("addresses") if isinstance(ev, dict) else None
    return addrs if isinstance(addrs, list) else None


def _address_for(addrs: list[dict], address_id: Any) -> dict | None:
    for a in addrs:
        if isinstance(a, dict) and str(a.get("id")) == str(address_id):
            return a
    return None


def _address_is_default(a: dict) -> bool:
    return bool(a.get("isDefault", a.get("def", False)))


def _favorites_products(evidence: list[dict]) -> list[dict] | None:
    ev = _first(evidence, "favorites")
    rows = (ev or {}).get("products") if isinstance(ev, dict) else None
    return rows if isinstance(rows, list) else None


def _detail_product(evidence: list[dict]) -> dict | None:
    ev = _first(evidence, "detail")
    return ev if isinstance(ev, dict) else None


def _name_matches(query: Any, name: Any) -> bool:
    q = _title_key(query)
    n = _title_key(name)
    if not q or not n:
        return False
    return q in n or n in q


def _cart_item_id(item: dict) -> str:
    return str(item.get("id", item.get("cartItemId", item.get("cart_item_id", ""))))


def _cart_matches(items: list[dict], params: dict) -> list[dict]:
    out = []
    for it in items:
        if not isinstance(it, dict):
            continue
        if params.get("productId") is not None and _pid(it) != str(params["productId"]):
            continue
        if params.get("spec") is not None and str(it.get("spec") or "") != str(params["spec"]):
            continue
        if params.get("productTitle") and not _name_matches(params["productTitle"], it.get("name")):
            continue
        out.append(it)
    return out


def _resolve_cart_item(items: list[dict], params: dict) -> tuple[dict | None, str]:
    """从 get_cart 证据唯一解析目标购物车行；有歧义/找不到时返回拒绝原因。"""
    has_selector = any(params.get(k) is not None and str(params.get(k)).strip() != ""
                       for k in ("productId", "spec", "productTitle"))
    matches = _cart_matches(items, params) if has_selector else list(items)
    if not matches:
        return None, "购物车中没有匹配的商品/规格"
    if len(matches) > 1:
        return None, "购物车中匹配到多个商品/规格，请指定具体商品后再试"
    return matches[0], ""


def _resolve_address(addrs: list[dict], params: dict) -> tuple[dict | None, str]:
    address_id = params.get("addressId")
    if address_id is not None:
        target = _address_for(addrs, address_id)
        return (target, "") if target is not None else (None, "指定地址不存在")
    keyword = params.get("addressKeyword")
    if not keyword:
        return None, "请指定要操作的收货地址（如收货人姓名或地址关键词）"
    q = _title_key(keyword)
    matches = []
    for a in addrs:
        if not isinstance(a, dict):
            continue
        haystack = _title_key(" ".join(str(a.get(k) or "") for k in ("name", "region", "detail")))
        if q and q in haystack:
            matches.append(a)
    if not matches:
        return None, "未找到匹配的收货地址"
    if len(matches) > 1:
        return None, "匹配到多个收货地址，请提供更具体的收货人/地址信息"
    return matches[0], ""


def _favorite_id(item: dict) -> str:
    return str(item.get("productId", item.get("product_id", item.get("id", ""))))


def _parse_time(value: Any) -> datetime | None:
    if value is None:
        return None
    if isinstance(value, datetime):
        return value if value.tzinfo else value.replace(tzinfo=timezone.utc)
    if isinstance(value, (int, float)):
        try:
            return datetime.fromtimestamp(float(value) / (1000 if value > 1e12 else 1), tz=timezone.utc)
        except Exception:
            return None
    if isinstance(value, list) and len(value) >= 3 and all(isinstance(x, (int, float)) for x in value[:3]):
        try:
            return datetime(int(value[0]), int(value[1]), int(value[2]), tzinfo=timezone.utc)
        except Exception:
            return None
    if isinstance(value, str):
        s = value.strip().replace("Z", "+00:00")
        try:
            dt = datetime.fromisoformat(s)
            return dt if dt.tzinfo else dt.replace(tzinfo=timezone.utc)
        except Exception:
            return None
    return None


def _coupon_owned(coupons: list[dict], template_id: Any) -> bool:
    now = datetime.now(timezone.utc)
    for c in coupons:
        if not isinstance(c, dict):
            continue
        if str(c.get("templateId", c.get("template_id", c.get("cid", "")))) != str(template_id):
            continue
        if bool(c.get("used")):
            continue
        exp = _parse_time(c.get("expireAt", c.get("expire_at", c.get("exp"))))
        if exp is not None and exp <= now:
            continue
        return True
    return False


def _title_key(s: Any) -> str:
    return re.sub(r"[\s，,。.]", "", str(s or "")).lower()


# --------------------------------------------------------------------- gates


def gate_open_page(params: dict, evidence: list[dict]):
    """纯页面打开型（无参数、无只读 evidence）：允许 steps=[]，仅打开业务页面/弹窗。"""
    return _ok(params)


def gate_cart_checkout(params: dict, evidence: list[dict]):
    items = _cart_items(evidence)
    if not items:
        return _reject("购物车为空")
    if not any(isinstance(it, dict) and _cart_item_selected(it) for it in items):
        return _reject("购物车没有选中的商品")
    return _ok(params)


def gate_buy_now(params: dict, evidence: list[dict]):
    detail = _detail_product(evidence)
    if not detail:
        return _reject("缺少商品详情只读证据")
    detail_pid = detail.get("product_id")
    if detail_pid is None:
        return _reject("商品详情缺少 id")
    if params.get("productId") is not None and str(params["productId"]) != str(detail_pid):
        return _reject("商品 id 与详情证据不一致")
    stock = (detail.get("fields") or {}).get("stock")
    if stock is not None and int(stock) <= 0:
        return _reject("商品暂时缺货")
    return _ok(params, productId=int(detail_pid))


def gate_order_cancel(params: dict, evidence: list[dict]):
    order = _order_for(evidence, params["orderNo"])
    if not order:
        return _reject("缺少对应订单的只读详情证据")
    status = str(order.get("status") or "")
    order_type = str(order.get("orderType", order.get("order_type")))
    active = bool(order.get("afterSaleActive", order.get("after_sale_active")))
    allowed = status == "待支付" or (status == "待发货" and order_type != "1")
    if active:
        return _reject("订单存在进行中的售后，暂不能取消")
    return _ok(params) if allowed else _reject(f"订单状态 {status} 不允许取消")


def gate_order_pay(params: dict, evidence: list[dict]):
    order = _order_for(evidence, params["orderNo"])
    if not order:
        return _reject("缺少对应订单的只读详情证据")
    status = str(order.get("status") or "")
    return _ok(params) if status == "待支付" else _reject(f"订单状态 {status} 不允许支付")


def gate_order_receive(params: dict, evidence: list[dict]):
    order = _order_for(evidence, params["orderNo"])
    if not order:
        return _reject("缺少对应订单的只读详情证据")
    status = str(order.get("status") or "")
    if bool(order.get("afterSaleActive", order.get("after_sale_active"))):
        return _reject("订单存在进行中的售后，暂不能确认收货")
    return _ok(params) if status == "待收货" else _reject(f"订单状态 {status} 不允许确认收货")


def gate_order_review(params: dict, evidence: list[dict]):
    order = _order_for(evidence, params["orderNo"])
    if not order:
        return _reject("缺少对应订单的只读详情证据")
    status = str(order.get("status") or "")
    if status != "已完成":
        return _reject(f"订单状态 {status} 不允许评价")
    product_id = params.get("productId")
    spec = params.get("spec")
    candidates = []
    for it in _items(order):
        if not isinstance(it, dict):
            continue
        if bool(it.get("reviewed")):
            continue
        if product_id is not None and _pid(it) != str(product_id):
            continue
        if spec is not None and str(it.get("spec") or "") != str(spec):
            continue
        candidates.append(it)
    if not candidates:
        return _reject("没有可评价的商品（可能已评价或指定商品与订单不匹配）")
    return _ok(params)


def gate_order_reorder(params: dict, evidence: list[dict]):
    order = _order_for(evidence, params["orderNo"])
    if not order:
        return _reject("缺少对应订单的只读详情证据")
    status = str(order.get("status") or "")
    return _ok(params) if status in ("已完成", "已取消") else _reject(f"订单状态 {status} 不允许再次购买")


def gate_after_sale_apply(params: dict, evidence: list[dict]):
    ev = _first(evidence, "after_sale_precheck")
    if not ev:
        return _reject("缺少售后预检证据")
    if ev.get("decision") != "eligible":
        return _reject(f"售后预检结论为 {ev.get('decision')}，不能打开申请入口")
    facts = ev.get("facts_used") or {}
    if str(facts.get("order_no") or "") != str(params["orderNo"]):
        return _reject("售后预检订单与操作订单不一致")
    evidence_type = str(facts.get("after_sale_type") or "")
    if evidence_type not in ("REFUND_ONLY", "RETURN_REFUND"):
        return _reject("售后类型不是可提交的仅退款/退货退款")
    requested_type = params.get("afterSaleType")
    if requested_type and str(requested_type) != evidence_type:
        return _reject("售后预检类型与操作类型不一致")
    if ev.get("items_valid") is False:
        return _reject("商品行/数量预检未通过")
    # 证据补全类型：planner 可以只给订单号，门禁从预检证据取明确类型
    return _ok(params, afterSaleType=evidence_type)


def gate_after_sale_cancel(params: dict, evidence: list[dict]):
    ev = _first(evidence, "after_sale_detail")
    ticket = (ev or {}).get("after_sale") if isinstance(ev, dict) else None
    if not isinstance(ticket, dict) or str(ticket.get("ticketNo") or "") != str(params["ticketNo"]):
        return _reject("缺少对应售后单的只读详情证据")
    status = str(ticket.get("status") or "")
    return _ok(params) if status in ("PENDING_REVIEW", "APPROVED") else _reject(f"售后状态 {status} 不允许取消")


def gate_after_sale_return(params: dict, evidence: list[dict]):
    ev = _first(evidence, "after_sale_detail")
    ticket = (ev or {}).get("after_sale") if isinstance(ev, dict) else None
    if not isinstance(ticket, dict) or str(ticket.get("ticketNo") or "") != str(params["ticketNo"]):
        return _reject("缺少对应售后单的只读详情证据")
    status = str(ticket.get("status") or "")
    typ = str(ticket.get("afterSaleType") or "")
    if typ != "RETURN_REFUND" or status != "APPROVED":
        return _reject("仅已同意的退货退款售后单可以填写退货物流")
    return _ok(params)


def gate_address_create(params: dict, evidence: list[dict]):
    if _addresses(evidence) is None:
        return _reject("缺少地址簿只读证据")
    return _ok(params)


def gate_address_edit(params: dict, evidence: list[dict]):
    addrs = _addresses(evidence)
    if addrs is None:
        return _reject("缺少地址簿只读证据")
    if params.get("addressId") is not None and _address_for(addrs, params["addressId"]) is None:
        return _reject("指定地址不存在")
    return _ok(params)


def gate_address_delete(params: dict, evidence: list[dict]):
    addrs = _addresses(evidence)
    if addrs is None:
        return _reject("缺少地址簿只读证据")
    target, reason = _resolve_address(addrs, params)
    if target is None:
        return _reject(reason)
    return _ok(params, addressId=int(target["id"]))


def gate_address_set_default(params: dict, evidence: list[dict]):
    addrs = _addresses(evidence)
    if addrs is None:
        return _reject("缺少地址簿只读证据")
    target, reason = _resolve_address(addrs, params)
    if target is None:
        return _reject(reason)
    if _address_is_default(target):
        return _reject("该地址已是默认地址")
    return _ok(params, addressId=int(target["id"]))


def gate_coupon_claim(params: dict, evidence: list[dict]):
    ev = _first(evidence, "coupon_templates")
    templates = (ev or {}).get("coupons") if isinstance(ev, dict) else None
    if not isinstance(templates, list) or not templates:
        return _reject("当前没有可领取的优惠券")
    target = None
    if params.get("couponTemplateId") is not None:
        for t in templates:
            if isinstance(t, dict) and str(t.get("id")) == str(params["couponTemplateId"]):
                target = t
                break
        if target is None:
            return _reject("指定优惠券模板不存在")
    elif params.get("couponTitle"):
        q = _title_key(params["couponTitle"])
        matches = [t for t in templates if isinstance(t, dict) and (
            q and (q in _title_key(t.get("title")) or _title_key(t.get("title")) in q)
        )]
        if not matches:
            return _reject("未找到匹配的可领取优惠券")
        if len(matches) > 1:
            return _reject("匹配到多张优惠券，请指定具体要领取的优惠券")
        target = matches[0]
    elif len(templates) == 1:
        target = templates[0]
    else:
        return _reject("请指定要领取的优惠券")
    template_id = target.get("id")
    owned_ev = _first(evidence, "coupons")
    owned = (owned_ev or {}).get("coupons") if isinstance(owned_ev, dict) else None
    if isinstance(owned, list) and _coupon_owned(owned, template_id):
        return _reject("该优惠券已领取且仍可使用")
    return _ok(
        params,
        couponTemplateId=int(template_id),
        couponTitle=str(target.get("title") or ""),
    )


def gate_favorite_add(params: dict, evidence: list[dict]):
    detail = _detail_product(evidence)
    if not detail:
        return _reject("缺少商品详情只读证据")
    favs = _favorites_products(evidence)
    if favs is None:
        return _reject("缺少收藏列表只读证据")
    detail_pid = detail.get("product_id")
    if detail_pid is None:
        return _reject("商品详情缺少 id")
    if params.get("productId") is not None and str(params["productId"]) != str(detail_pid):
        return _reject("商品 id 与详情证据不一致")
    if params.get("productTitle") and not _name_matches(params["productTitle"], detail.get("name")):
        return _reject("商品名称与商品详情证据不匹配")
    if any(isinstance(p, dict) and _pid(p) == str(detail_pid) for p in favs):
        return _reject("该商品已在收藏夹中")
    return _ok(params, productId=int(detail_pid))


def gate_favorite_remove(params: dict, evidence: list[dict]):
    favs = _favorites_products(evidence)
    if favs is None:
        return _reject("缺少收藏列表只读证据")
    if not favs:
        return _reject("收藏夹没有可取消收藏的商品")
    product_id = params.get("productId")
    if product_id is not None:
        match = next((p for p in favs if isinstance(p, dict) and _pid(p) == str(product_id)), None)
        if match is None:
            return _reject("该商品不在收藏夹中")
        return _ok(params, productId=int(product_id))
    if params.get("productTitle"):
        matches = [p for p in favs if isinstance(p, dict) and _name_matches(params["productTitle"], p.get("name"))]
        if not matches:
            return _reject("收藏夹中未找到匹配的商品")
        if len(matches) > 1:
            return _reject("收藏夹中匹配到多个商品，请指定具体商品")
        return _ok(params, productId=int(_pid(matches[0])))
    if len(favs) == 1 and isinstance(favs[0], dict) and _pid(favs[0]):
        return _ok(params, productId=int(_pid(favs[0])))
    return _reject("请指定要取消收藏的商品")


def gate_cart_add(params: dict, evidence: list[dict]):
    detail = _detail_product(evidence)
    if not detail:
        return _reject("缺少商品详情只读证据")
    detail_pid = detail.get("product_id")
    if detail_pid is None:
        return _reject("商品详情缺少 id")
    if params.get("productId") is not None and str(params["productId"]) != str(detail_pid):
        return _reject("商品 id 与详情证据不一致")
    if params.get("productTitle") and not _name_matches(params["productTitle"], detail.get("name")):
        return _reject("商品名称与商品详情证据不匹配")
    stock = (detail.get("fields") or {}).get("stock")
    if stock is not None and int(stock) <= 0:
        return _reject("商品暂时缺货")
    return _ok(params, productId=int(detail_pid), quantity=int(params.get("quantity") or 1))


def gate_cart_update_quantity(params: dict, evidence: list[dict]):
    items = _cart_items(evidence)
    if items is None:
        return _reject("缺少购物车只读证据")
    if not items:
        return _reject("购物车为空")
    item, reason = _resolve_cart_item(items, params)
    if item is None:
        return _reject(reason)
    return _ok(params, cartItemId=int(_cart_item_id(item)))


def gate_cart_set_selected(params: dict, evidence: list[dict]):
    items = _cart_items(evidence)
    if items is None:
        return _reject("缺少购物车只读证据")
    if not items:
        return _reject("购物车为空")
    item, reason = _resolve_cart_item(items, params)
    if item is None:
        return _reject(reason)
    return _ok(params, cartItemId=int(_cart_item_id(item)))


def gate_cart_select_all(params: dict, evidence: list[dict]):
    items = _cart_items(evidence)
    if items is None:
        return _reject("缺少购物车只读证据")
    if not items:
        return _reject("购物车为空")
    return _ok(params)


def gate_cart_remove(params: dict, evidence: list[dict]):
    items = _cart_items(evidence)
    if items is None:
        return _reject("缺少购物车只读证据")
    if not items:
        return _reject("购物车为空")
    item, reason = _resolve_cart_item(items, params)
    if item is None:
        return _reject(reason)
    return _ok(params, cartItemId=int(_cart_item_id(item)))


def gate_cart_delete_selected(params: dict, evidence: list[dict]):
    items = _cart_items(evidence)
    if items is None:
        return _reject("缺少购物车只读证据")
    selected = [it for it in items if isinstance(it, dict) and _cart_item_selected(it)]
    if not selected:
        return _reject("购物车没有选中的商品")
    ids = []
    for it in selected:
        raw = _cart_item_id(it)
        if not raw.isdigit():
            return _reject("购物车商品行 id 不合法")
        ids.append(int(raw))
    return _ok(params, cartItemIds=ids)


def gate_review_useful(params: dict, evidence: list[dict]):
    ev = _first(evidence, "review_excerpts")
    if not ev:
        return _reject("缺少商品评价只读证据")
    evidence_pid = ev.get("product_id")
    if params.get("productId") is not None and evidence_pid is not None and str(params["productId"]) != str(evidence_pid):
        return _reject("商品 id 与评价证据不一致")
    if evidence_pid is None:
        return _reject("评价证据缺少商品 id")
    reviews = ev.get("reviews")
    if not isinstance(reviews, list) or not reviews:
        return _reject("当前没有可点“有用”的评价")
    target = None
    if params.get("reviewId") is not None:
        target = next((r for r in reviews if isinstance(r, dict) and _review_id(r) == str(params["reviewId"])), None)
        if target is None:
            return _reject("指定评价不存在")
    elif params.get("reviewIndex") is not None:
        idx = int(params["reviewIndex"])
        if idx < 1 or idx > len(reviews):
            return _reject("指定评价序号超出当前评价列表范围")
        target = reviews[idx - 1]
    elif len(reviews) == 1:
        target = reviews[0]
    else:
        return _reject("请指定要点“有用”的评价（评价序号或评价 id）")
    rid = _review_id(target)
    if not rid.isdigit():
        return _reject("评价证据缺少有效评价 id")
    return _ok(params, productId=int(evidence_pid), reviewId=int(rid))


GATE_FUNCTIONS = {
    "open_page": gate_open_page,
    "cart_checkout": gate_cart_checkout,
    "buy_now": gate_buy_now,
    "order_cancel": gate_order_cancel,
    "order_pay": gate_order_pay,
    "order_receive": gate_order_receive,
    "order_review": gate_order_review,
    "order_reorder": gate_order_reorder,
    "after_sale_apply": gate_after_sale_apply,
    "after_sale_cancel": gate_after_sale_cancel,
    "after_sale_return": gate_after_sale_return,
    "address_create": gate_address_create,
    "address_edit": gate_address_edit,
    "address_delete": gate_address_delete,
    "address_set_default": gate_address_set_default,
    "coupon_claim": gate_coupon_claim,
    "favorite_add": gate_favorite_add,
    "favorite_remove": gate_favorite_remove,
    "cart_add": gate_cart_add,
    "cart_update_quantity": gate_cart_update_quantity,
    "cart_set_selected": gate_cart_set_selected,
    "cart_select_all": gate_cart_select_all,
    "cart_remove": gate_cart_remove,
    "cart_delete_selected": gate_cart_delete_selected,
    "review_useful": gate_review_useful,
}

# 启动时强制注册表门禁引用契约：任何新增卡片忘记实现 gate 都会在 import 时失败
from app.graph1.ui_action_registry import UI_ACTIONS  # noqa: E402

_missing_gates = sorted({s.gate for s in UI_ACTIONS.values() if s.gate not in GATE_FUNCTIONS})
if _missing_gates:
    raise RuntimeError(f"UI action 注册表引用了未实现的 gate: {_missing_gates}")
