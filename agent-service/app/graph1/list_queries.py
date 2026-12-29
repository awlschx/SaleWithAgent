"""识别完整的购物车/可领券列表查询，并从已校验的 Java 查询结果生成列表。"""
import re


_LOOK = r"(?:请)?(?:帮我)?(?:查看一下|查看|看看|看下|看一下|查询|查一下|查查|查|看)?"
_CART = _LOOK + r"(?:我(?:的)?)?购物车(?:里|中)?(?:的?(?:商品|东西)|(?:都有|有)(?:什么|哪些)(?:商品|东西)?)?"
_COUPON = (_LOOK + r"(?:现在|目前|今天)?(?:都?有(?:什么|哪些)|哪些|有什么)?"
           r"(?:可(?:以)?领(?:取)?|能领(?:取)?)(?:的)?(?:优惠券|券)")
_COUPON += "|" + _LOOK + r"(?:现在|目前)?(?:有(?:什么|哪些)|哪些)(?:优惠券|券)(?:可以|可|能)领(?:取)?"
_ORDERS = _LOOK + r"(?:(?:我(?:的)?)?(?:最近|最新)(?:的)?订单(?:的)?状态|我的订单(?:列表|状态)?)"
_OWN_COUPONS = _LOOK + r"(?:我的(?:优惠券|券)|我(?:还)?有(?:什么|哪些)(?:优惠券|券)|我(?:已)?领(?:了|取了|取的)(?:什么|哪些)?(?:优惠券|券))"
_CLAUSE = re.compile(rf"(?P<get_cart>{_CART})|(?P<list_available_coupons>{_COUPON})|(?P<list_my_orders>{_ORDERS})|(?P<get_my_coupons>{_OWN_COUPONS})")
_JOIN = re.compile(r"[，,。；;、\s]*(?:再|顺便|同时|以及|还有|和|并且|并)?[，,\s]*")


def list_query_tools(text: str) -> tuple[str, ...]:
    """整句须由列表查询组成。带筛选、比较、写指令等额外内容时交回通用流程。"""
    text = text.strip().rstrip("。！？?!").strip()
    tools = []
    pos = 0
    while pos < len(text):
        match = _CLAUSE.match(text, pos)
        if not match:
            return ()
        tool = match.lastgroup
        if tool not in tools:
            tools.append(tool)
        if match.end() == len(text):
            break
        pos = _JOIN.match(text, match.end()).end()
        if pos == len(text):
            return ()
    return tuple(tools)


def list_query_answer(evidence: list[dict]) -> str:
    sections = []
    for entry in evidence:
        if entry["kind"] == "cart":
            items = entry["cart"]["items"]
            lines = [f"- {row['name']} × {row['quantity']}" for row in items]
            sections.append("购物车商品\n" + "\n".join(lines) if lines else "您的购物车目前是空的。")
        elif entry["kind"] == "orders":
            lines = [f"- {row['orderNo']}：{row['status']}" for row in entry["orders"]]
            sections.append("最近订单状态\n" + "\n".join(lines) if lines else "您目前没有订单。")
        elif entry["kind"] == "coupon_templates":
            lines = []
            for coupon in entry["coupons"]:
                if coupon["remainingStock"] > 0:
                    category = coupon.get("category") or "全场通用"
                    lines.append(f"- {coupon['title']}（满 {coupon['minAmount']} 元减 {coupon['offAmount']} 元，{category}）")
            sections.append("领券中心当前有库存的券\n" + "\n".join(lines) if lines else "领券中心目前没有可领的优惠券。")
        elif entry["kind"] == "coupons":
            lines = []
            for coupon in entry["coupons"]:
                status = "，已使用" if coupon.get("used") is True else ""
                expiry = f"，有效期至 {coupon['expireAt']}" if coupon.get("expireAt") else ""
                lines.append(f"- {coupon['title']}（满 {coupon['minAmount']} 元减 {coupon['offAmount']} 元{status}{expiry}）")
            sections.append("已有优惠券（本次查询范围）\n" + "\n".join(lines) if lines else "本次查询没有找到已有优惠券。")
        else:
            # 包括 Java 明确拒绝或未找到的结果，不能描述成空列表。
            sections.append(entry.get("message") or "暂时无法获取查询结果。")
    return "\n\n".join(sections)
