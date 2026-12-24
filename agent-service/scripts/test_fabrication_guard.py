# -*- coding: utf-8 -*-
"""编造守卫自检：没调工具却报商品数据 → 触发重试；纯追问/拒绝文案不能误判。

    python scripts/test_fabrication_guard.py

用例 1 直接复刻 2026-12-10 00:00 的事故回复（id 全在库里，商品全对不上）。
"""
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from langchain_core.messages import AIMessage, HumanMessage, ToolMessage  # noqa: E402

from app.save_focus import fabrication_problems, is_fabricated, product_claims, retry_reason  # noqa: E402


INCIDENT = """“彰显气质”属于主观表达，拾光百货商品库中无直接匹配结果。  
但我们可以从高质感、设计感强、常被用于提升个人形象的品类切入，例如：

- 真丝围巾（id=1203｜298.00元）
- 复古圆框眼镜（非处方，id=1347｜185.00元）
- 皮质手账本套装（id=1422｜168.00元）
- 香薰加湿器（莫兰迪色系，id=745｜299.00元）
- 不锈钢保温杯（极简磨砂款，id=38｜152.00元）

这些商品在详情页均标注有“高级感”“轻奢”“北欧风”等关键词，且销量/库存真实可售。"""


def resp(text, tool_calls=None, tool_text=None):
    msgs = [HumanMessage("我想买一些比较能彰显我的气质的商品，你有什么推荐的吗")]
    if tool_calls:
        msgs.append(AIMessage(content="", tool_calls=[
            {"name": "search_products", "args": {"query": q}, "id": f"c{i}"}
            for i, q in enumerate(tool_calls)
        ]))
        for i, t in enumerate(tool_text or []):
            msgs.append(ToolMessage(content=t, tool_call_id=f"c{i}", name="search_products"))
    msgs.append(AIMessage(content=text))
    return {"messages": msgs}


def check_incident():
    r = resp(INCIDENT)
    claims = product_claims(INCIDENT)
    assert "id_kv" in claims and "bullet_list" in claims, claims
    assert is_fabricated(r) is True
    assert retry_reason(r, buying_intent=True) == "ungrounded_claims"
    print("OK 事故回复被判编造（id= + 项目符号价格列表）")


def check_strict_lines():
    text = "为你找到 3 件：\n1203｜真丝围巾｜298元"
    assert is_fabricated(resp(text)) is True
    assert "product_lines" in product_claims(text)
    print("OK 严格商品行仍判编造")


def check_refusal_not_flagged():
    for text in ("没有找到符合条件的商品。",
                 "这个方向暂无合适商品，需要我换个品类看看吗？",
                 "您的预算大概是多少？我好帮你缩小范围。"):
        assert is_fabricated(resp(text)) is False, text
        assert retry_reason(resp(text), buying_intent=True) == "tool_miss"
    print("OK 拒绝文案/追问不误判为编造（仅 tool_miss）")


def check_single_bullet_price():
    one = "- 预算控制在 300 元以内比较合适"
    assert product_claims(one) == [], product_claims(one)
    two = "- 围巾 298元\n- 眼镜 185元"
    assert "bullet_list" in product_claims(two)
    print("OK 单条预算不误伤，两条带价列表才判")


def check_with_tools_not_fabricated():
    text = "- 真丝围巾（id=1203｜298.00元）"
    r = resp(text, tool_calls=["围巾"], tool_text=["检索方向：围巾\n1203｜真丝围巾｜298元"])
    assert is_fabricated(r) is False
    assert retry_reason(r, buying_intent=True) == ""
    print("OK 调了工具且数据可溯源不算编造")


def check_context_grounded():
    focus = {"current": {"items": [
        {"id": 1203, "name": "真丝围巾", "price": 298.0},
        {"id": 1347, "name": "复古圆框眼镜", "price": 185.0},
    ]}}
    # 没调工具，但引用了焦点里展示过的商品（重复提问/追问）→ 放行
    r = resp("- 真丝围巾（id=1203｜298.00元）")
    assert is_fabricated(r, focus) is False
    assert retry_reason(r, buying_intent=True, focus=focus) == "tool_miss"
    # 严格行 + id= 都能对上
    r = resp("1203｜真丝围巾｜298元")
    assert is_fabricated(r, focus) is False
    # 价格与展示时不一致 → 拦截
    r = resp("1203｜真丝围巾｜199元")
    assert is_fabricated(r, focus) is True, "价格对不上也得拦"
    # 不在焦点里的 id → 拦截
    r = resp("9999｜不存在的耳机｜1元")
    assert is_fabricated(r, focus) is True
    # 无 id 的价目列表：能对上已知名称/价格才放行
    r = resp("- 真丝围巾 298元\n- 复古圆框眼镜 185元")
    assert is_fabricated(r, focus) is False
    r = resp("- 真丝围巾 298元\n- 品牌神秘香水 599元")
    assert is_fabricated(r, focus) is True
    print("OK 上下文已展示商品可引用；价格不符/未知 id 仍拦截")


def check_history_grounded():
    # 历史 assistant 回复里展示过的商品可以复述（用户重复问同一件事）
    r = {"messages": [
        HumanMessage("之前问过耳机"),
        AIMessage("为你找到：\n1203｜真丝围巾｜298元"),
        HumanMessage("刚才那个多少钱"),
        AIMessage("1203｜真丝围巾｜298元"),
    ]}
    assert is_fabricated(r) is False
    print("OK 历史回复里展示过的商品可以复述")


def check_history_loose_format():
    """历史回复是旧样式（- 名称（id=123｜价格元））时，也要能作为可复述来源。"""
    old_reply = ("“彰显气质”属于主观表达\n"
                 "- 真丝围巾（id=1203｜298.00元）\n"
                 "- 复古圆框眼镜（id=1347｜185.00元）")
    r = {"messages": [
        HumanMessage("我想买点有气质的"),
        AIMessage(old_reply),
        HumanMessage("刚才那两款多少钱"),
        AIMessage(old_reply),
    ]}
    assert fabrication_problems(r) == [], fabrication_problems(r)
    assert is_fabricated(r) is False
    print("OK 宽松格式的历史回复也能作为来源（id= 形式）")


def check_tools_plus_extra_fake():
    # 调了工具，但回复里混入工具没返回的 id → 也要拦
    r = resp("1203｜真丝围巾｜298元\n9999｜编造耳机｜1元",
             tool_calls=["围巾"], tool_text=["检索方向：围巾\n1203｜真丝围巾｜298元"])
    assert is_fabricated(r) is True
    print("OK 调了工具但混入未知 id 仍拦截")


def check_non_buying_no_tool():
    r = resp("你好，我是拾光百货的购物助手。")
    assert retry_reason(r, buying_intent=False) == ""
    assert retry_reason(r, buying_intent=True) == "tool_miss"
    print("OK 无购买意图不强推重试，有购买意图判 tool_miss")


if __name__ == "__main__":
    for fn in (check_incident, check_strict_lines, check_refusal_not_flagged,
               check_single_bullet_price, check_with_tools_not_fabricated,
               check_context_grounded, check_history_grounded, check_history_loose_format,
               check_tools_plus_extra_fake, check_non_buying_no_tool):
        fn()
    print("编造守卫自检全部通过")
