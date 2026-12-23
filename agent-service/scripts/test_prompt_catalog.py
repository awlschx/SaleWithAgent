# -*- coding: utf-8 -*-
"""提示词 / 工具 schema 与商品库品类对齐自检（products_seed_2000.sql：40 个品类）。

    python scripts/test_prompt_catalog.py
"""
import os
import sys
from pathlib import Path
from typing import get_args

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

from app import tools  # noqa: E402
from app.prompts import blocks  # noqa: E402
from app.prompts.system import PROMPT_VER, SYSTEM_V5  # noqa: E402

EXPECTED = {
    "手机", "平板电脑", "笔记本电脑", "耳机", "智能手表", "显示器",
    "鼠标", "键盘", "路由器", "音箱", "摄像头", "充电器", "移动电源", "U盘与硬盘",
    "扫地机器人", "电饭煲", "吹风机", "台灯", "空气净化器", "咖啡机", "跑步机",
    "T恤", "运动鞋", "牛仔裤", "双肩包", "墨镜", "机械手表",
    "洗发水", "面霜", "口红", "电动牙刷",
    "零食", "咖啡豆", "茶叶",
    "保温杯", "床品四件套", "瑜伽垫", "收纳箱",
    "宠物粮", "纸尿裤",
}


def check_category_schema():
    assert set(get_args(tools.ProductCategory)) == EXPECTED, get_args(tools.ProductCategory)
    schema = tools.search_products.tool_call_schema.model_json_schema()
    props = schema["properties"]
    cat = props["category"]
    values = set()
    for part in cat.get("anyOf", [cat]):
        values |= set(part.get("enum", []) or [])
    assert values == EXPECTED, (len(values), values - EXPECTED, EXPECTED - values)
    print(f"OK 工具 schema 的 category 枚举 = {len(EXPECTED)} 个品类，与 seed 一致")


def check_docstring_examples():
    doc = tools.search_products.description or ""
    for stale in ("香水", "项链", "「办公室提神」→ query=\"咖啡\"", "→ 服饰", "→ 数码"):
        assert stale not in doc, f"docstring 仍有过期示例/映射: {stale}"
    for fresh in ("口红", "面霜", "零食", "咖啡豆", "茶叶", "T恤", "牛仔裤"):
        assert fresh in doc, f"docstring 缺少新库品类示例: {fresh}"
    assert "category" in doc and "留空" in doc
    print("OK 工具说明中的场景示例已换成新库真实存在的品类")


def check_prompt_version():
    assert PROMPT_VER == "v5", PROMPT_VER
    assert "综合百货" in SYSTEM_V5 and "category" in SYSTEM_V5 and "留空" in SYSTEM_V5
    assert "禁止传枚举外的值" in SYSTEM_V5
    assert "香水" not in SYSTEM_V5 and "项链" not in SYSTEM_V5
    # 格式示例价格区间不再是旧库的 99–385
    assert "99–385" not in SYSTEM_V5 and "49–2999" in SYSTEM_V5
    print("OK SYSTEM_V5 已按新商品库更新（PROMPT_VER=v5，禁用枚举外 category）")


def check_category_coercion():
    Input = tools.SearchProductsInput
    m = Input.model_validate({"query": "跳绳", "category": "跳绳"})
    assert m.category is None, m.category
    assert Input.model_validate({"query": "耳机", "category": "耳机"}).category == "耳机"
    assert Input.model_validate({"query": "t恤", "category": "t恤"}).category == "T恤"
    assert Input.model_validate({"query": "u盘与硬盘", "category": "u盘与硬盘"}).category == "U盘与硬盘"
    assert Input.model_validate({"query": "耳机"}).category is None
    print("OK 枚举外 category（如 跳绳）归一化为 None，不抛参数校验错误")


def check_tool_ainvoke_unknown_category():
    """走完整工具调用路径（pydantic 校验 → 函数体）：枚举外 category 不能变成工具异常。"""
    import asyncio
    from app.context import user_id_var

    class R:
        status_code = 200
        text = '{"code":200,"message":"ok","data":"1｜测试耳机｜1元"}'

        def json(self):
            return {"code": 200, "message": "ok", "data": "1｜测试耳机｜1元"}

    class C:
        async def get(self, **kw):
            return R()

        async def post(self, **kw):
            return R()

    class E:
        async def aembed_query(self, q):
            return [0.0] * 1024

    async def ladder(q, attempts):
        return [{"id": 1, "distance": 0.9}], attempts[0]

    original = (tools.get_client, tools.embed_model, tools._run_ladder)
    tools.get_client = lambda: C()
    tools.embed_model = E()
    tools._run_ladder = ladder
    token = user_id_var.set(8)
    try:
        out = asyncio.run(tools.search_products.ainvoke({"query": "跳绳", "category": "跳绳"}))
    finally:
        user_id_var.reset(token)
        tools.get_client, tools.embed_model, tools._run_ladder = original
    text = out if isinstance(out, str) else str(out)
    assert "检索方向：跳绳" in text and "1｜测试耳机｜1元" in text, text
    assert "Error invoking tool" not in text
    print("OK 工具端到端 ainvoke：枚举外 category 不抛错（按未指定分类检索）")


def check_focus_block_rule():
    text = blocks.render_focus_block({
        "current": {"items": [{"id": 1, "name": "示例耳机", "price": 99}]},
    })
    assert "不得作为检索结果或推荐依据" not in text, "focus block 规则仍与 v3/v4 溯源口径冲突"
    assert "逐字一致" in text and "search_products" in text
    print("OK focus 注入规则与引用已展示商品的现行口径一致")


if __name__ == "__main__":
    check_category_schema()
    check_docstring_examples()
    check_prompt_version()
    check_category_coercion()
    check_tool_ainvoke_unknown_category()
    check_focus_block_rule()
    print("提示词 / 品类对齐自检全部通过")
