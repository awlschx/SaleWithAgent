# -*- coding: utf-8 -*-
"""N5 建库脚本自检：分页/校验/向量化/暂存切换/回滚/主流程。

    python scripts/test_create_milvus.py

不连 Java、不连 Milvus、不调 embedding API（全部假实现）。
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

from app import create_product_milvus as cpm  # noqa: E402


class FakeResponse:
    def __init__(self, status=200, payload=None, text=None, json_error=False):
        self.status_code = status
        self._payload = payload
        self._json_error = json_error
        self.text = text if text is not None else json.dumps(payload or {}, ensure_ascii=False)

    def json(self):
        if self._json_error:
            raise ValueError("not json")
        return self._payload


class FakeHttp:
    def __init__(self, responses):
        self.responses = list(responses)
        self.calls = []

    async def get(self, **kwargs):
        self.calls.append(kwargs)
        item = self.responses.pop(0)
        if isinstance(item, Exception):
            raise item
        return item


class FakeEmbed:
    def __init__(self, dim=1024, fail=False, count_mismatch=False, bad_dim=False, nan=False):
        self.dim = dim
        self.fail = fail
        self.count_mismatch = count_mismatch
        self.bad_dim = bad_dim
        self.nan = nan
        self.calls = []

    async def aembed_documents(self, texts):
        self.calls.append(list(texts))
        if self.fail:
            raise RuntimeError("embed boom")
        n = len(texts) - 1 if self.count_mismatch else len(texts)
        out = [[0.0] * self.dim for _ in range(n)]
        if self.bad_dim and out:
            out = [out[0][:-1]] + out[1:]
        if self.nan and out:
            out[0][0] = float("nan")
        return out


class FakeMilvus:
    def __init__(self, existing=None):
        self.collections = {k: list(v) for k, v in (existing or {}).items()}
        self.calls = []
        self.fail_upsert = None
        self.fail_rename = None
        self.bad_staging_count = False
        self.fail_drop = None

    def has_collection(self, name):
        self.calls.append(("has", name))
        return name in self.collections

    def create_collection(self, name, dimension=None, metric_type="COSINE", **kw):
        self.calls.append(("create", name, dimension, metric_type))
        self.collections[name] = []

    def upsert(self, name, rows, **kw):
        self.calls.append(("upsert", name, len(rows)))
        if self.fail_upsert == name:
            raise RuntimeError("upsert boom")
        self.collections.setdefault(name, []).extend(rows)

    def get_collection_stats(self, name, **kw):
        self.calls.append(("stats", name))
        count = len(self.collections.get(name, []))
        if self.bad_staging_count and name == cpm.STAGING_COLLECTION:
            count -= 1
        return {"row_count": count}

    def rename_collection(self, old, new, **kw):
        self.calls.append(("rename", old, new))
        if self.fail_rename == (old, new):
            raise RuntimeError("rename boom")
        if old not in self.collections or new in self.collections:
            raise RuntimeError(f"bad rename {old}->{new}")
        self.collections[new] = self.collections.pop(old)

    def drop_collection(self, name, **kw):
        self.calls.append(("drop", name))
        if self.fail_drop == name:
            raise RuntimeError("drop boom")
        self.collections.pop(name, None)


def page(ids, has_more=False, next_cursor=None, spec="规格X", price=10.0):
    items = [{
        "id": i, "name": f"商品{i}", "category": "手机",
        "spec": spec, "price": price + i,
    } for i in ids]
    return {
        "code": 200, "message": "ok",
        "data": {"items": items, "hasMore": has_more, "nextCursor": next_cursor},
    }


def rows(n, offset=0):
    return [{
        "id": offset + i, "vector": [0.1, 0.2], "price": 1.0 + i, "category": "手机",
    } for i in range(1, n + 1)]


def expect_build_error(responses, **kw):
    http = FakeHttp(responses)
    try:
        asyncio.run(cpm.fetch_all_products(http, "http://java", "tok", **kw))
    except cpm.BuildError as e:
        return str(e)
    raise AssertionError("应当抛 BuildError")


def check_fetch_success():
    http = FakeHttp([
        FakeResponse(200, page([1, 2], True, 2)),
        FakeResponse(200, page([3], False, 3, spec="黑色 标准版")),
    ])
    products = asyncio.run(cpm.fetch_all_products(http, "http://java/", "tok", page_size=2))
    assert [p["id"] for p in products] == [1, 2, 3], products
    assert products[2]["spec_text"] == "黑色 标准版"
    assert http.calls[0]["url"] == "http://java/internal/products/all", http.calls[0]
    assert http.calls[0]["params"] == {"limit": 2, "currentProductId": 0}
    assert http.calls[1]["params"] == {"limit": 2, "currentProductId": 2}
    assert http.calls[0]["headers"]["X-Internal-Token"] == "tok"
    # 文本模板：name + category + spec（支持旧 specs 列表）
    assert cpm.product_text(products[0]) == "商品1 手机 规格X", cpm.product_text(products[0])
    legacy = cpm._validate_product(
        {"id": 9, "name": "A", "category": "耳机", "price": 9, "specs": ["a", "b"]}, 1)
    assert cpm.product_text(legacy) == "A 耳机 a b", cpm.product_text(legacy)
    print("OK 分页拉取 + 字段校验 + name/category/spec 文本模板")


def check_fetch_errors():
    cases = [
        [httpx.ConnectError("down")],
        [FakeResponse(500, text="boom")],
        [FakeResponse(200, json_error=True)],
        [FakeResponse(200, {"code": 400, "message": "bad", "data": None})],
        [FakeResponse(200, {"code": 200, "data": None})],
        [FakeResponse(200, {"code": 200, "data": {"items": "x", "hasMore": False}})],
        [FakeResponse(200, {"code": 200, "data": {"items": [], "hasMore": "no"}})],
        [FakeResponse(200, {"code": 200, "data": {"items": [{"id": 1}], "hasMore": True, "nextCursor": None}})],
        [FakeResponse(200, {"code": 200, "data": {"items": [], "hasMore": True, "nextCursor": 1}})],
        [FakeResponse(200, {"code": 200, "data": {"items": [], "hasMore": False, "nextCursor": None}})],
        # 游标未前进
        [FakeResponse(200, page([1], True, 0)), FakeResponse(200, page([1], False, 1))],
        # 跨页重复 id
        [FakeResponse(200, page([1], True, 1)), FakeResponse(200, page([1], False, 1))],
        # 字段非法
        [FakeResponse(200, {"code": 200, "data": {"items": [
            {"id": 1, "name": "", "category": "手机", "price": 1, "spec": "x"}],
            "hasMore": False, "nextCursor": None}})],
        [FakeResponse(200, {"code": 200, "data": {"items": [
            {"id": True, "name": "a", "category": "手机", "price": 1, "spec": "x"}],
            "hasMore": False, "nextCursor": None}})],
        [FakeResponse(200, {"code": 200, "data": {"items": [
            {"id": 1, "name": "a", "category": "手机", "price": "abc", "spec": "x"}],
            "hasMore": False, "nextCursor": None}})],
    ]
    for i, responses in enumerate(cases, 1):
        msg = expect_build_error(responses, page_size=2)
        assert msg, i
    print(f"OK 上游/契约/分页异常全部 fail-fast（{len(cases)} 类）")


def check_build_rows():
    products = [
        {"id": 1, "name": "a", "category": "手机", "price": 1.0, "spec_text": "s"},
        {"id": 2, "name": "b", "category": "手机", "price": 2.0, "spec_text": "s"},
        {"id": 3, "name": "c", "category": "手机", "price": 3.0, "spec_text": "s"},
    ]
    embed = FakeEmbed()
    out = asyncio.run(cpm.build_rows(products, embed, batch_size=2))
    assert len(out) == 3 and len(embed.calls) == 2
    assert out[0]["id"] == 1 and out[0]["category"] == "手机" and out[0]["price"] == 1.0
    assert out[0]["vector"] == [0.0] * 1024
    for bad, label in (
        (FakeEmbed(fail=True), "embed 抛错"),
        (FakeEmbed(count_mismatch=True), "向量条数不符"),
        (FakeEmbed(bad_dim=True), "维度不符"),
        (FakeEmbed(nan=True), "NaN"),
    ):
        try:
            asyncio.run(cpm.build_rows(products, bad, batch_size=2))
        except cpm.BuildError:
            continue
        raise AssertionError(f"应当抛 BuildError: {label}")
    try:
        asyncio.run(cpm.build_rows([], embed))
    except cpm.BuildError:
        pass
    else:
        raise AssertionError("空商品列表应抛 BuildError")
    print("OK 分批向量化：条数/维度/NaN/空列表校验")


def check_rebuild_fresh_and_replace():
    # 全新构建
    c = FakeMilvus()
    new = rows(3)
    cpm.rebuild_collection(c, new)
    assert c.collections.get("products") == new, c.collections
    assert "products__staging" not in c.collections
    assert ("create", "products__staging", 1024, "COSINE") in c.calls, c.calls

    # 替换现役集合
    old = rows(2, offset=100)
    c = FakeMilvus({"products": old})
    cpm.rebuild_collection(c, new)
    assert c.collections["products"] == new
    assert "products__backup" not in c.collections
    names = [(x[0], x[1]) for x in c.calls if x[0] in ("rename", "drop")]
    assert ("rename", "products") in names
    assert ("drop", "products__backup") in names
    print("OK 暂存构建 + 校验 + 换名切换（全新/替换）")


def check_rebuild_failures_keep_old():
    old = rows(2, offset=100)
    new = rows(3)

    # 写暂存失败：旧集合不动，暂存清理
    c = FakeMilvus({"products": old})
    c.fail_upsert = "products__staging"
    try:
        cpm.rebuild_collection(c, new)
    except RuntimeError:
        pass
    else:
        raise AssertionError("upsert 失败应抛出")
    assert c.collections["products"] == old
    assert "products__staging" not in c.collections

    # row_count 校验失败：旧集合不动，暂存清理
    c = FakeMilvus({"products": old})
    c.bad_staging_count = True
    try:
        cpm.rebuild_collection(c, new)
    except cpm.BuildError:
        pass
    else:
        raise AssertionError("row_count 不符应抛 BuildError")
    assert c.collections["products"] == old
    assert "products__staging" not in c.collections

    # 第二次 rename 失败：回滚备份，旧集合仍在
    c = FakeMilvus({"products": old})
    c.fail_rename = ("products__staging", "products")
    try:
        cpm.rebuild_collection(c, new)
    except RuntimeError:
        pass
    else:
        raise AssertionError("rename 失败应抛出")
    assert c.collections.get("products") == old, c.collections
    assert "products__backup" not in c.collections
    assert "products__staging" not in c.collections

    # 空 rows 拒绝
    c = FakeMilvus({"products": old})
    try:
        cpm.rebuild_collection(c, [])
    except cpm.BuildError:
        pass
    else:
        raise AssertionError("空 rows 应拒绝")
    assert c.collections["products"] == old
    print("OK 失败分支：暂存清理 / 计数校验 / rename 回滚 / 空数据拒绝，旧集合不丢")


def check_recovery_and_leftovers():
    old = rows(2, offset=100)
    new = rows(3)
    # 上次中断：products 不在、backup 在 → 自动恢复后再重建
    c = FakeMilvus({"products__backup": old})
    cpm.rebuild_collection(c, new)
    assert c.collections["products"] == new
    assert "products__backup" not in c.collections

    # 遗留 staging 清理后重建
    c = FakeMilvus({"products": old, "products__staging": [{"junk": 1}]})
    cpm.rebuild_collection(c, new)
    assert c.collections["products"] == new
    assert "products__staging" not in c.collections
    print("OK 中断恢复（backup 恢复）与遗留 staging 清理")


def check_main():
    orig = (cpm.get_milvus, cpm.get_client, cpm.embed, cpm.close_client, cpm.close_milvus)
    fake_milvus = FakeMilvus()
    fake_http = FakeHttp([FakeResponse(200, page([1, 2], False, 2))])
    fake_embed = FakeEmbed()

    async def no_close():
        return None

    cpm.get_milvus = lambda: fake_milvus
    cpm.get_client = lambda: fake_http
    cpm.embed = fake_embed
    cpm.close_client = no_close
    cpm.close_milvus = lambda: None
    try:
        rc = asyncio.run(cpm.main())
        assert rc == 0, rc
        assert len(fake_milvus.collections.get("products", [])) == 2
        # 上游契约异常 → 退出码 1，且不动 products
        cpm.get_client = lambda: FakeHttp([FakeResponse(200, {"code": 500, "message": "bad", "data": None})])
        rc = asyncio.run(cpm.main())
        assert rc == 1, rc
        assert len(fake_milvus.collections.get("products", [])) == 2
        # 缺环境变量 → 退出码 2
        saved = {k: os.environ.pop(k, None) for k in ("JAVA_BASE_URL", "INTERNAL_TOKEN")}
        try:
            rc = asyncio.run(cpm.main())
            assert rc == 2, rc
        finally:
            for k, v in saved.items():
                if v is not None:
                    os.environ[k] = v
    finally:
        cpm.get_milvus, cpm.get_client, cpm.embed, cpm.close_client, cpm.close_milvus = orig
    print("OK main 主流程：成功=0 / 契约失败=1（旧集合不动）/ 缺配置=2")


if __name__ == "__main__":
    check_fetch_success()
    check_fetch_errors()
    check_build_rows()
    check_rebuild_fresh_and_replace()
    check_rebuild_failures_keep_old()
    check_recovery_and_leftovers()
    check_main()
    print("N5 建库脚本自检全部通过")
