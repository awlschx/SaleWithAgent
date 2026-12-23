# -*- coding: utf-8 -*-
"""get_product_detail 自检：真实响应解析、焦点补全 id、空/契约异常/网络异常兜底与文案。

    python scripts/test_product_detail.py
"""
import asyncio
import json
import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

import httpx  # noqa: E402

from app import tools  # noqa: E402
from app.context import user_id_var  # noqa: E402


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


class FakeClient:
    def __init__(self, result):
        self.result = result
        self.calls = []

    async def get(self, **kwargs):
        self.calls.append(kwargs)
        if isinstance(self.result, Exception):
            raise self.result
        return self.result


def ok(data):
    return FakeResponse(200, {"code": 200, "message": "ok", "data": data})


FOCUS = {"current": {"items": [{"id": 5, "name": "冷萃咖啡液", "price": 49.0}]}}
RAW = "5|冷萃咖啡液规格|[500ml]类别|咖啡价格|49.00销量|120库存|5"


def run_detail(resp, focus=FOCUS, user_id=8, **kw):
    client = FakeClient(resp)
    tools.get_client = lambda: client
    tools._focus_from_context = lambda: focus
    token = user_id_var.set(user_id)
    try:
        out = asyncio.run(tools.get_product_detail.coroutine(**kw))
    finally:
        user_id_var.reset(token)
    return out, client.calls


def check_success_and_focus():
    # 正常：指定 id
    out, calls = run_detail(ok(RAW), product_id=5)
    assert "冷萃咖啡液" in out and "id=5" in out, repr(out)
    assert "规格：[500ml]" in out and "类别：咖啡" in out and "价格：49.00元" in out, repr(out)
    assert "销量：120" in out and "库存：5" in out, repr(out)
    assert calls and calls[0]["url"].endswith("/internal/products/5"), calls

    # 不传 product_id：焦点只有一款时自动补全
    out, calls = run_detail(ok(RAW), product_id=None)
    assert "冷萃咖啡液" in out, repr(out)
    assert calls[0]["url"].endswith("/internal/products/5"), calls

    # 多款候选不传 id：要求反问，不得乱猜
    focus2 = {"current": {"items": [
        {"id": 5, "name": "冷萃咖啡液"}, {"id": 6, "name": "挂耳咖啡"},
    ]}}
    out, calls = run_detail(ok(RAW), focus=focus2, product_id=None)
    assert "当前展示了多款商品" in out and not calls, (out, calls)

    # 明确传不在焦点里的 id：拒绝
    out, calls = run_detail(ok(RAW), product_id=999)
    assert "不在当前会话的候选商品里" in out and not calls, (out, calls)
    print("OK 正常详情 + 焦点补全/多款反问/越界 id 拒绝")


def check_response_errors():
    out, calls = run_detail(FakeResponse(500, raw_text="boom"), product_id=5)
    assert out == "商品详情查询失败（HTTP 500），请稍后再试。", repr(out)
    assert calls, "应当真的发起了请求"

    out, _ = run_detail(ok(None), product_id=5)
    assert out == "商品详情查询失败（上游返回异常），请稍后再试。", repr(out)

    out, _ = run_detail(FakeResponse(200, {"code": 400, "message": "bad", "data": "x"}), product_id=5)
    assert out == "商品详情查询失败（上游返回异常），请稍后再试。", repr(out)

    out, _ = run_detail(FakeResponse(200, raw_text="<html>", json_raises=True), product_id=5)
    assert out == "商品详情查询失败（上游返回异常），请稍后再试。", repr(out)

    out, _ = run_detail(ok(""), product_id=5)
    assert out == "没有找到该商品的详细信息（可能已下架或不存在）。", repr(out)

    out, _ = run_detail(httpx.ConnectError("down"), product_id=5)
    assert out == "商品详情查询暂时不可用，请稍后再试。", repr(out)

    out, calls = run_detail(ok(RAW), product_id=5, user_id=None)
    assert "缺少用户上下文" in out and not calls, (out, calls)
    print("OK 非 200 / 契约异常 / 空 data / 网络异常 / 缺 user_id 均不抛异常且文案区分")


def check_format_fallback():
    raw = "5|冷萃咖啡液 规格特别版|其他格式"
    out = tools._format_product_detail(5, raw, FOCUS)
    assert "冷萃咖啡液 规格特别版" in out and raw in out, repr(out)
    print("OK 非预期详情形态时原样返回，不丢字段")


if __name__ == "__main__":
    check_format_fallback()
    check_success_and_focus()
    check_response_errors()
    print("商品详情工具自检全部通过")
