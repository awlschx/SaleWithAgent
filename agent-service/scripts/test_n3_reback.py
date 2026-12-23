# -*- coding: utf-8 -*-
"""N3 自检：回表响应校验。

覆盖：
  - 正常回表（200 + 非空 data）直接返回，不触发 SQL
  - 200 但 data 为空串 / 纯空白 / null / 非字符串 / 非 JSON / code 非 200 → 都走 SQL 兜底
  - 回表网络异常 → 走 SQL 兜底
  - 区分「没找到」（回表与 SQL 都正常但空）与「上游异常」（SQL HTTP 非 200 / 契约异常）
  - 解析器 _parse_java_result 的直接断言

    python scripts/test_n3_reback.py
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

HEAD = "检索方向：耳机\n"


class FakeResponse:
    def __init__(self, status=200, body=None, raw_text=None, json_raises=False):
        self.status_code = status
        self._body = body
        self._raw = raw_text
        self._json_raises = json_raises
        self.text = raw_text if raw_text is not None else json.dumps(body or {}, ensure_ascii=False)

    def json(self):
        if self._json_raises:
            raise ValueError("not json")
        return self._body


def ok(data):
    return FakeResponse(200, {"code": 200, "message": "ok", "data": data})


class FakeClient:
    def __init__(self, get_result, post_result=None):
        self.get_result = get_result
        self.post_result = post_result
        self.calls = []

    async def get(self, **kwargs):
        self.calls.append("get")
        if isinstance(self.get_result, Exception):
            raise self.get_result
        return self.get_result

    async def post(self, **kwargs):
        self.calls.append("post")
        if isinstance(self.post_result, Exception):
            raise self.post_result
        return self.post_result


class FakeEmbed:
    async def aembed_query(self, q):
        return [0.0] * 1024


async def fake_ladder(query_emb, attempts):
    return [{"id": 1, "distance": 0.9}], attempts[0]


def run_search(get_result, post_result=None):
    client = FakeClient(get_result, post_result)
    tools.get_client = lambda: client
    tools.embed_model = FakeEmbed()
    tools._run_ladder = fake_ladder
    user_id_var.set(8)
    out = asyncio.run(tools.search_products.coroutine(
        query="耳机", category=None, price_max=None, price_min=None, scene=None))
    return out, client.calls


def check_parser():
    p = tools._parse_java_result
    assert p(ok("1｜耳机｜99元"), "x") == ("1｜耳机｜99元", None)
    assert p(ok(""), "x") == ("", None)
    assert p(ok("   "), "x") == ("", None)
    d, err = p(ok(None), "x")
    assert d is None and "data_null" in err, (d, err)
    d, err = p(FakeResponse(200, {"code": 200, "data": ["a"]}), "x")
    assert d is None and "data_type=list" in err, (d, err)
    d, err = p(FakeResponse(200, {"code": 400, "message": "bad", "data": "x"}), "x")
    assert d is None and "code=400" in err, (d, err)
    d, err = p(FakeResponse(200, raw_text="<html>", json_raises=True), "x")
    assert d is None and "invalid_json" in err, (d, err)
    d, err = p(FakeResponse(500, raw_text="oops"), "x")
    assert d is None and "http=500" in err, (d, err)
    print("OK 解析器：非 200 / 非 JSON / code 非 200 / data null / 类型错误 都识别为异常")


def check_normal():
    out, calls = run_search(ok("1｜耳机｜99元"))
    assert out == HEAD + "1｜耳机｜99元", repr(out)
    assert calls == ["get"], calls
    print("OK 正常回表：直接返回，不打 SQL")


def check_empty_or_null_falls_back():
    for bad in (ok(""), ok("   "), ok(None), ok(["x"]), FakeResponse(200, raw_text="{", json_raises=True),
                FakeResponse(200, {"code": 500, "message": "err", "data": "x"})):
        out, calls = run_search(bad, ok("1｜耳机｜99元"))
        assert out == HEAD + "1｜耳机｜99元", (bad.text, repr(out))
        assert calls == ["get", "post"], (bad.text, calls)
    # 回表网络异常也要走 SQL
    out, calls = run_search(httpx.ConnectError("down"), ok("1｜耳机｜99元"))
    assert out == HEAD + "1｜耳机｜99元", repr(out)
    assert calls == ["get", "post"], calls
    print("OK 200 空/空白/null/非字符串/坏 JSON/code 非 200/网络异常 → 全部 SQL 兜底")


def check_no_result_vs_upstream_error():
    # 回表空 + SQL 也空 → 是"没找到"，不是服务异常
    out, _ = run_search(ok(""), ok(""))
    assert out == HEAD + "没有找到符合条件的商品。", repr(out)
    # 回表 null + SQL HTTP 500 → 明确失败文案
    out, _ = run_search(ok(None), FakeResponse(500, raw_text="boom"))
    assert out == HEAD + "商品搜索失败（HTTP 500），请稍后再试。", repr(out)
    # 回表空 + SQL 200 但契约异常（data null）→ 明确失败文案，不冒充"没找到"
    out, _ = run_search(ok(""), ok(None))
    assert out == HEAD + "商品搜索失败（上游返回异常），请稍后再试。", repr(out)
    # 回表空 + SQL 返回 Java 的"没有找到符合条件的商品"文本 → 原样作为无结果
    out, _ = run_search(ok(""), ok("没有找到符合条件的商品"))
    assert out == HEAD + "没有找到符合条件的商品", repr(out)
    print("OK 区分「没找到」与「上游异常」")


if __name__ == "__main__":
    check_parser()
    check_normal()
    check_empty_or_null_falls_back()
    check_no_result_vs_upstream_error()
    print("N3 回表校验自检全部通过")
