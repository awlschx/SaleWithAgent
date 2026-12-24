# -*- coding: utf-8 -*-
"""售后政策：规则 schema + 规则引擎 + 政策 RAG 建库/检索 + 两个工具 + graph1 接入自检。

    python scripts/test_after_sale_policy.py

不联网、不调真实 LLM/Java/embedding API；政策索引使用临时 Milvus Lite 文件验证建库/检索/重建。
"""
import asyncio
import json
import os
import sys
import tempfile
import typing
from datetime import datetime, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

from langchain_core.messages import AIMessage, AIMessageChunk, HumanMessage  # noqa: E402
from pydantic import ValidationError  # noqa: E402
from pymilvus import MilvusClient  # noqa: E402

import app.graph1.node as node_mod  # noqa: E402
from app import policy_rag, tools  # noqa: E402
from app.after_sale_rules import (  # noqa: E402
    PolicyConfigError,
    PolicyDocument,
    PolicyNotEffectiveError,
    build_facts,
    eval_condition,
    evaluate_policy,
    get_policy,
    load_policy,
)
from app.create_policy_milvus import rebuild_collection  # noqa: E402
from app.graph1.graph import build_graph  # noqa: E402
from app.graph1.intent import Intent  # noqa: E402
from app.graph1.plan import Plan, PlanStep  # noqa: E402
from app.prompts.system import PARSER_PROMPT, PLANNER_PROMPT, RESPONDER_PROMPT  # noqa: E402

TZ = ZoneInfo("Asia/Shanghai")
NOW = datetime(2026, 12, 21, 12, 0, 0, tzinfo=TZ)


# ---------------------------------------------------------------------------
# 规则 schema / 规则引擎
# ---------------------------------------------------------------------------

def check_policy_schema_and_loading():
    policy = get_policy()
    assert policy.schema_version == 1
    assert policy.policy_id == "after-sale"
    assert policy.policy_version == "2026-12-21.2"
    assert policy.timezone == "Asia/Shanghai"
    assert policy.defaults.decision == "ineligible"
    assert policy.defaults.message == "不好意思，不允许退货"
    assert len(policy.rules) == 12
    assert len({r.id for r in policy.rules}) == 12

    # 规则文件权限最小/未知字段、重复 id、非法 op 均应被 schema 拒绝
    base = {
        "schema_version": 1, "policy_id": "t", "policy_version": "v1",
        "effective_from": "2026-01-01T00:00:00+08:00", "timezone": "Asia/Shanghai",
        "defaults": {"decision": "ineligible", "reason_code": "X", "message": "no"},
        "rules": [{
            "id": "R1", "title": "t", "when": {"fact": "a", "op": "eq", "value": 1},
            "decision": "eligible", "reason_code": "Y", "message": "yes", "citation": "c",
        }],
    }
    with tempfile.TemporaryDirectory(dir=ROOT, prefix=".policy_test_") as td:
        def write(obj, name="p.yaml"):
            p = Path(td) / name
            if isinstance(obj, str):
                p.write_text(obj, encoding="utf-8")
            else:
                import yaml
                p.write_text(yaml.safe_dump(obj, allow_unicode=True), encoding="utf-8")
            return p

        p = write(base)
        doc = load_policy(p)
        assert doc.rules[0].id == "R1"

        dup = json.loads(json.dumps(base))
        dup["rules"].append(dict(dup["rules"][0]))
        try:
            load_policy(write(dup, "dup.yaml"))
            raise AssertionError("重复 rule id 应校验失败")
        except PolicyConfigError as e:
            assert "重复" in str(e)

        bad_op = json.loads(json.dumps(base))
        bad_op["rules"][0]["when"] = {"fact": "a", "op": "matches", "value": 1}
        try:
            load_policy(write(bad_op, "op.yaml"))
            raise AssertionError("非法 op 应校验失败")
        except PolicyConfigError:
            pass

        bad_in = json.loads(json.dumps(base))
        bad_in["rules"][0]["when"] = {"fact": "a", "op": "in", "value": "x"}
        try:
            load_policy(write(bad_in, "in.yaml"))
            raise AssertionError("in 的 value 非列表应校验失败")
        except PolicyConfigError:
            pass

        bad_tz = json.loads(json.dumps(base))
        bad_tz["timezone"] = "Mars/Olympus"
        try:
            load_policy(write(bad_tz, "tz.yaml"))
            raise AssertionError("未知时区应校验失败")
        except PolicyConfigError:
            pass

        try:
            load_policy(write("not: [a\n", "bad.yaml"))
            raise AssertionError("坏 YAML 应失败")
        except PolicyConfigError:
            pass

        try:
            load_policy(write([1, 2], "list.yaml"))
            raise AssertionError("非对象顶层应失败")
        except PolicyConfigError:
            pass

        # 生效窗口：未生效与已过期都必须 fail closed
        future = json.loads(json.dumps(base))
        future["effective_from"] = "2099-01-01T00:00:00+08:00"
        doc_future = load_policy(write(future, "future.yaml"))
        try:
            evaluate_policy(doc_future, {}, now=NOW)
            raise AssertionError("未生效政策应拒绝判定")
        except PolicyNotEffectiveError:
            pass

        expired = json.loads(json.dumps(base))
        expired["effective_from"] = "2026-01-01T00:00:00+08:00"
        expired["effective_until"] = "2026-01-02T00:00:00+08:00"
        doc_expired = load_policy(write(expired, "expired.yaml"))
        try:
            evaluate_policy(doc_expired, {}, now=NOW)
            raise AssertionError("过期政策应拒绝判定")
        except PolicyNotEffectiveError:
            pass

    # 条件树三值逻辑：all/any/not、缺事实 UNKNOWN
    cond = node_from_dict({"all": [
        {"fact": "a", "op": "eq", "value": 1},
        {"any": [
            {"fact": "b", "op": "gt", "value": 5},
            {"not": {"fact": "c", "op": "eq", "value": "x"}},
        ]},
    ]})
    state, miss = eval_condition(cond, {"a": 1, "b": 6, "c": "y"})
    assert state == "true" and miss == set(), (state, miss)
    state, miss = eval_condition(cond, {"a": 1, "b": 4, "c": "x"})
    assert state == "false", state
    state, miss = eval_condition(cond, {"a": 1, "c": "x"})
    assert state == "unknown" and miss == {"b"}, (state, miss)
    # is_null / is_not_null：键存在为 null 才可判定，键缺失是缺事实
    null_cond = node_from_dict({"fact": "order.receive_time", "op": "is_null"})
    assert eval_condition(null_cond, {"order": {"receive_time": None}})[0] == "true"
    assert eval_condition(null_cond, {"order": {"receive_time": "2026-12-20T10:00:00"}})[0] == "false"
    st, miss = eval_condition(null_cond, {"order": {}})
    assert st == "unknown" and miss == {"order.receive_time"}, (st, miss)
    # 类型不可比较按不满足处理，不让脏数据抛异常
    bad_type = node_from_dict({"fact": "a", "op": "gte", "value": 3})
    assert eval_condition(bad_type, {"a": "not-a-number"})[0] == "false"

    # 通用缺事实→need_info：没有 TRUE 但有 UNKNOWN 时返回 need_info，而不是默认 ineligible
    from app.after_sale_rules import PolicyDocument as PD
    doc = PD.model_validate({
        "schema_version": 1, "policy_id": "t", "policy_version": "v1",
        "effective_from": "2026-01-01T00:00:00+08:00", "timezone": "Asia/Shanghai",
        "defaults": {"decision": "ineligible", "reason_code": "D", "message": "default"},
        "rules": [{
            "id": "R1", "title": "t", "when": {"fact": "x", "op": "eq", "value": 1},
            "decision": "eligible", "reason_code": "Y", "message": "yes", "citation": "c",
        }],
    })
    r = evaluate_policy(doc, {"x": None}, now=NOW)
    assert r["decision"] == "need_info" and r["reason_code"] == "MISSING_FACTS", r
    assert "x" in r["missing_fields"] and r["message"].startswith("信息不足"), r
    # 面向用户/LLM 的字段是中文信息项，不能把后端字段路径拼进 message 或 missing_info
    assert r["missing_info"] == ["其他订单信息"], r
    assert "x" not in r["message"], r
    r = evaluate_policy(doc, {"x": 2}, now=NOW)
    assert r["decision"] == "ineligible" and r["matched_rule_id"] is None, r
    print("OK 规则 schema 校验/生效窗口/条件三值逻辑/缺事实 need_info/默认兜底")


def node_from_dict(data):
    from app.after_sale_rules import Condition
    return Condition.model_validate(data)


def _eval(status, order_type, receive_hours_ago, after_sale_type, policy=None,
          after_sale_active=False, paid=True):
    policy = policy or get_policy()
    recv = None if receive_hours_ago is None else (NOW - timedelta(hours=receive_hours_ago)).isoformat()
    order = {"status": status, "orderType": order_type, "receiveTime": recv,
             "paidAt": (NOW - timedelta(hours=2)).isoformat() if paid else None,
             "afterSaleActive": after_sale_active}
    facts = build_facts(order, after_sale_type, policy, now=NOW)
    return evaluate_policy(policy, facts, now=NOW)


def check_policy_v1_matrix():
    fixed = "不好意思，不允许退货"

    r = _eval("待发货", 0, None, "REFUND_ONLY")
    assert r["decision"] == "eligible" and r["matched_rule_id"] == "AS-201", r
    assert "整单仅退款" in r["citation"] and r["guidance"] and r["policy_version"] == "2026-12-21.2"

    r = _eval("待收货", 0, 9999, "REFUND_ONLY")  # 待收货无时间限制（即使 receiveTime 很旧）
    assert r["decision"] == "eligible" and r["matched_rule_id"] == "AS-202", r

    r = _eval("待发货", 0, None, "RETURN_REFUND")
    assert r["decision"] == "ineligible" and r["matched_rule_id"] == "AS-101" and r["message"] == fixed, r

    r = _eval("待收货", 0, None, "RETURN_REFUND")
    assert r["decision"] == "ineligible" and r["matched_rule_id"] == "AS-102" and r["message"] == fixed, r

    # 已完成 7×24h 内：仅退款/退货退款都允许；含 168 小时边界
    for typ, rule_id in (("REFUND_ONLY", "AS-204"), ("RETURN_REFUND", "AS-203")):
        r = _eval("已完成", 0, 167, typ)
        assert r["decision"] == "eligible" and r["matched_rule_id"] == rule_id, (typ, r)
        r = _eval("已完成", 0, 168, typ)
        assert r["decision"] == "eligible" and r["matched_rule_id"] == rule_id, ("boundary", typ, r)
        r = _eval("已完成", 0, 168.0001, typ)
        assert r["decision"] == "ineligible" and r["matched_rule_id"] == "AS-301", ("over", typ, r)
        assert r["message"] == fixed

    # 已完成但缺少签收时间 → 明确 ineligible（AS-302），与 Java 规则一致，不误走 need_info
    r = _eval("已完成", 0, None, "RETURN_REFUND")
    assert r["decision"] == "ineligible" and r["matched_rule_id"] == "AS-302", r
    assert r["message"] == fixed

    # 秒杀订单：已支付支持整单仅退款；退货退款/未支付/超时按 Java 口径拒绝
    r = _eval("待发货", 1, None, "REFUND_ONLY")
    assert r["decision"] == "eligible" and r["matched_rule_id"] == "AS-201", r
    assert "整单仅退款" in r["message"]
    r = _eval("待发货", 1, None, "RETURN_REFUND")
    assert r["decision"] == "ineligible" and r["matched_rule_id"] == "AS-101" and r["message"] == fixed, r
    r = _eval("已完成", 1, 1, "RETURN_REFUND")
    assert r["decision"] == "ineligible" and r["matched_rule_id"] == "SK-002", r
    assert r["message"] == "秒杀订单仅支持仅退款"
    r = _eval("已完成", 1, 1, "REFUND_ONLY")
    assert r["decision"] == "eligible" and r["matched_rule_id"] == "AS-204", r
    r = _eval("待发货", 1, None, "REFUND_ONLY", paid=False)
    assert r["decision"] == "ineligible" and r["matched_rule_id"] == "SK-001", r
    assert "尚未支付" in r["message"]
    r = _eval("已完成", 1, 168.1, "RETURN_REFUND")
    assert r["decision"] == "ineligible" and r["matched_rule_id"] == "AS-301" and r["message"] == fixed, r

    # 换货 / 待支付 / 已取消
    r = _eval("已完成", 0, 1, "EXCHANGE")
    assert r["decision"] == "ineligible" and r["matched_rule_id"] == "AS-002", r
    assert "换货" in r["message"]
    for status_type in ("待支付", "已取消"):
        r = _eval(status_type, 0, None, "REFUND_ONLY")
        assert r["decision"] == "ineligible" and r["matched_rule_id"] is None, r
        assert r["message"] == fixed and r["reason_code"] == "RULE_NOT_MATCHED"

    # 已有进行中的售后：优先由 AS-003 拒绝重复预检（不依赖具体订单状态/售后类型）
    r = _eval("待发货", 0, None, "REFUND_ONLY", after_sale_active=True)
    assert r["decision"] == "ineligible" and r["matched_rule_id"] == "AS-003", r
    assert "进行中的售后" in r["message"] and "我的-我的售后" in r["guidance"], r
    r = _eval("已完成", 0, 1, "RETURN_REFUND", after_sale_active=True)
    assert r["decision"] == "ineligible" and r["matched_rule_id"] == "AS-003", r
    # 换货规则最高（Python 层先拒绝换货）；已有进行中售后优先级高于可申请规则、低于状态/类型规则
    r = _eval("已完成", 0, 1, "EXCHANGE", after_sale_active=True)
    assert r["matched_rule_id"] == "AS-002", r
    r = _eval("待发货", 1, None, "REFUND_ONLY", after_sale_active=True)
    assert r["matched_rule_id"] == "AS-003", r
    r = _eval("待发货", 1, None, "RETURN_REFUND", after_sale_active=True)
    assert r["matched_rule_id"] == "AS-101", r

    # 事实组装：naive LocalDateTime 按 Asia/Shanghai 解释
    policy = get_policy()
    order = {"status": "已完成", "orderType": 0, "receiveTime": "2026-12-21T10:00:00"}
    facts = build_facts(order, "RETURN_REFUND", policy, now=NOW)
    assert facts["hours_since_receive"] == 2.0, facts
    assert facts["request"]["after_sale_type"] == "RETURN_REFUND"
    print("OK 售后 v1 决策矩阵：待发货/待收货/已完成 7×24h 边界/超时/缺签收时间/秒杀/换货/默认规则")


# ---------------------------------------------------------------------------
# 政策 RAG：条款文档 / 建库 / 检索
# ---------------------------------------------------------------------------

class FakeEmbed:
    def __init__(self, dim=1024, fail=False):
        self.dim = dim
        self.fail = fail
        self.calls = []

    async def aembed_documents(self, texts):
        self.calls.append(texts)
        if self.fail:
            raise RuntimeError("embed down")
        return [[0.01 * (i + 1)] * self.dim for i in range(len(texts))]

    async def aembed_query(self, text):
        return [0.01] * self.dim


class FakeMilvus:
    def __init__(self, hits=None, has=True, exc=None):
        self.hits = hits if hits is not None else []
        self.has = has
        self.exc = exc
        self.search_calls = []

    def has_collection(self, name):
        return self.has

    def search(self, **kwargs):
        self.search_calls.append(kwargs)
        if self.exc:
            raise self.exc
        return [self.hits]


def check_policy_clause_documents():
    policy = get_policy()
    docs = policy_rag.clause_documents(policy)
    assert len(docs) == len(policy.rules) + 1, len(docs)
    ids = [d["rule_id"] for d in docs]
    assert "AS-201" in ids and ids[-1] == "DEFAULT"
    for d in docs:
        assert d["citation"] and d["title"] and d["decision"] in (
            "eligible", "ineligible", "need_info", "manual_review",
        )
        assert d["rule_id"] in d["search_text"] and d["citation"] in d["search_text"]
    default_doc = docs[-1]
    assert default_doc["citation"] == policy.defaults.citation

    rows = asyncio.run(policy_rag.build_policy_rows(policy, FakeEmbed()))
    assert len(rows) == len(docs)
    for i, row in enumerate(rows, start=1):
        assert row["id"] == i and len(row["vector"]) == policy_rag.POLICY_EMBED_DIM
        assert row["policy_version"] == policy.policy_version
        assert row["rule_id"] in ids and row["citation"]
        assert "search_text" not in row

    # 维度/NaN/数量不匹配失败
    class BadDim(FakeEmbed):
        async def aembed_documents(self, texts):
            return [[0.1] * 10 for _ in texts]

    class BadNaN(FakeEmbed):
        async def aembed_documents(self, texts):
            return [[float("nan")] * self.dim for _ in texts]

    class Short(FakeEmbed):
        async def aembed_documents(self, texts):
            return [[0.1] * self.dim]

    for fake, needle in ((BadDim(), "维度"), (BadNaN(), "NaN"), (Short(), "数量")):
        try:
            asyncio.run(policy_rag.build_policy_rows(policy, fake))
            raise AssertionError(f"应失败: {needle}")
        except policy_rag.PolicyIndexError as e:
            assert needle in str(e), (needle, e)
    try:
        asyncio.run(policy_rag.build_policy_rows(policy, FakeEmbed(fail=True)))
        raise AssertionError("embedding 失败应抛出")
    except policy_rag.PolicyIndexError as e:
        assert "向量化失败" in str(e)
    print("OK 政策条款文档渲染 + 建库行校验（维度/NaN/数量/embedding 异常）")


def check_policy_search_helper():
    hits = [
        {"id": 1, "distance": 0.82, "entity": {
            "rule_id": "AS-203", "policy_version": "2026-12-21.2", "title": "已完成订单 7×24 小时内可申请退货退款",
            "decision": "eligible", "reason_code": "COMPLETED_RETURN_REFUND_ELIGIBLE",
            "citation": "已完成普通订单在签收后 7×24 小时内可申请退货退款。", "guidance": "去订单详情申请",
        }},
        {"id": 2, "distance": 0.31, "rule_id": "AS-301", "policy_version": "2026-12-21.2",
         "title": "已完成订单超过 7×24 小时", "decision": "ineligible", "reason_code": "COMPLETED_WINDOW_EXCEEDED",
         "citation": "超过时限不支持。", "guidance": ""},
    ]
    client = FakeMilvus(hits)
    out = policy_rag.search_policy_clauses([0.1] * 1024, "2026-12-21.2", limit=3, min_score=0.5, client=client)
    assert len(out) == 1 and out[0]["rule_id"] == "AS-203", out
    assert out[0]["citation"] and out[0]["score"] == 0.82
    call = client.search_calls[0]
    assert call["collection_name"] == "policies"
    assert 'policy_version == "2026-12-21.2"' in call["filter"]
    assert call["limit"] == 3 and "citation" in call["output_fields"]

    # 索引不存在/检索异常/空结果
    for cli, expected in ((FakeMilvus(has=False), "尚未建立"), (FakeMilvus(exc=RuntimeError("boom")), "检索失败")):
        try:
            policy_rag.search_policy_clauses([0.1] * 1024, "v", client=cli)
            raise AssertionError("应失败")
        except policy_rag.PolicyIndexError as e:
            assert expected in str(e), (expected, e)
    assert policy_rag.search_policy_clauses([0.1] * 1024, "v", client=FakeMilvus([])) == []
    try:
        policy_rag.search_policy_clauses([], "v", client=FakeMilvus([]))
        raise AssertionError("空向量应拒绝")
    except policy_rag.PolicyIndexError:
        pass
    print("OK 政策检索：policy_version 过滤、min_score 截断、entity/top-level 字段兼容、失败语义")


def check_policy_milvus_lite_integration():
    """真实 Milvus Lite 临时库：显式 schema 建库 → 检索 → 再次重建（staging/backup 切换）。"""
    policy = get_policy()
    rows = asyncio.run(policy_rag.build_policy_rows(policy, FakeEmbed()))
    with tempfile.TemporaryDirectory(dir=ROOT / "data", prefix="policy_test_", ignore_cleanup_errors=True) as td:
        uri = str(Path(td) / "policy_test.db")
        client = MilvusClient(uri=uri)
        try:
            rebuild_collection(client, rows)
            assert client.has_collection(policy_rag.POLICY_COLLECTION)
            assert not client.has_collection(policy_rag.POLICY_STAGING_COLLECTION)
            assert not client.has_collection(policy_rag.POLICY_BACKUP_COLLECTION)
            stats = client.get_collection_stats(policy_rag.POLICY_COLLECTION)
            assert int(stats.get("row_count", 0)) == len(rows), stats
            # 健康检查：当前版本 available，旧版本明确不可用
            status = policy_rag.policy_index_status(policy.policy_version, client=client)
            assert status["available"] is True and status["rows"] == len(rows), status
            old_status = policy_rag.policy_index_status("1999-01-01", client=client)
            assert old_status["available"] is False and "not found" in old_status["reason"], old_status
            verified = policy_rag.verify_policy_index(policy, client=client)
            assert verified["ok"] is True and verified["actual_rows"] == len(policy_rag.clause_documents(policy)), verified
            old_policy = policy.model_copy(update={"policy_version": "1999-01-01"})
            old_verified = policy_rag.verify_policy_index(old_policy, client=client)
            assert old_verified["ok"] is False and old_verified["missing_rule_ids"], old_verified

            found = policy_rag.search_policy_clauses(
                [0.01] * 1024, policy.policy_version, limit=3, min_score=0.0, client=client,
            )
            assert found, "应检索到条款"
            for c in found:
                assert c["policy_version"] == policy.policy_version, c
                assert c["rule_id"] and c["citation"] and c["title"]
            # 版本过滤：旧版本查不到
            assert policy_rag.search_policy_clauses(
                [0.01] * 1024, "1999-01-01", limit=3, client=client,
            ) == []

            # 第二次重建：走 policies → backup → staging 切换，旧备份应被清理
            rebuild_collection(client, rows)
            assert int(client.get_collection_stats(policy_rag.POLICY_COLLECTION).get("row_count", 0)) == len(rows)
            assert not client.has_collection(policy_rag.POLICY_BACKUP_COLLECTION)
            assert not client.has_collection(policy_rag.POLICY_STAGING_COLLECTION)

            # 空数据拒绝重建，现役集合保持
            try:
                rebuild_collection(client, [])
                raise AssertionError("空数据应拒绝")
            except policy_rag.PolicyIndexError:
                pass
            assert client.has_collection(policy_rag.POLICY_COLLECTION)
        finally:
            client.close()
    print("OK 政策索引（Milvus Lite 临时库）：显式 schema 建库、版本过滤检索、二次重建换名切换、空数据拒绝")


# ---------------------------------------------------------------------------
# 两个工具
# ---------------------------------------------------------------------------

def check_precheck_tool():
    calls = []
    real_internal = tools._internal_json_request
    real_policy = tools.get_policy

    def make_support(status, order_type=0, receive_hours_ago=None, after_sale_active=False,
                     items=None, items_valid=None, item_error_code=None, item_error_message=None,
                     apply_amount=None, max_refund_amount=None, full_order_required=None,
                     items_provided=None, full_order_auto_selected=False, paid=True,
                     after_sale_type="REFUND_ONLY", policy_version="2026-12-21.2",
                     java_decision=None, java_reason=None, java_matched=None,
                     java_message=None, java_order_rule_id=None):
        recv = None if receive_hours_ago is None else (
            datetime.now(TZ) - timedelta(hours=receive_hours_ago)
        ).isoformat()
        if full_order_required is None:
            full_order_required = order_type == 1 or status in ("待发货", "待收货")
        policy = get_policy()
        order = {
            "status": status, "orderType": order_type, "receiveTime": recv,
            "paidAt": (datetime.now(TZ) - timedelta(hours=2)).isoformat() if paid else None,
            "afterSaleActive": after_sale_active,
        }
        facts = build_facts(order, after_sale_type, policy)
        order_result = evaluate_policy(policy, facts)
        decision = java_decision or order_result["decision"]
        reason_code = java_reason or order_result["reason_code"]
        matched_rule_id = java_matched if java_matched is not None else order_result.get("matched_rule_id")
        message = java_message or order_result.get("message")
        order_rule_id = java_order_rule_id
        if java_decision is None and decision == "eligible" and items_valid is False:
            decision = "ineligible"
            reason_code = "AFTER_SALE_ITEM_INVALID"
            order_rule_id = order_result.get("matched_rule_id")
            matched_rule_id = None
            message = item_error_message or "售后商品不在订单中或数量不合法"
        return {
            "orderNo": "SG20261220103000123",
            "status": status,
            "orderType": order_type,
            "receiveTime": recv,
            "paidAt": (datetime.now(TZ) - timedelta(hours=2)).isoformat() if paid else None,
            "afterSaleActive": after_sale_active,
            "afterSaleType": after_sale_type,
            "policyVersion": policy_version,
            "decision": decision,
            "reasonCode": reason_code,
            "matchedRuleId": matched_rule_id,
            "matchedRuleTitle": order_result.get("matched_rule_title") if matched_rule_id else None,
            "message": message,
            "orderRuleId": order_rule_id,
            "decisionSource": "JAVA_RULE_METADATA",
            "fullOrderRequired": full_order_required,
            "itemsProvided": bool(items) if items_provided is None else items_provided,
            "fullOrderAutoSelected": full_order_auto_selected,
            "itemsValid": items_valid,
            "itemErrorCode": item_error_code,
            "itemErrorMessage": item_error_message,
            "applyAmount": apply_amount,
            "maxRefundAmount": max_refund_amount,
            "items": items or [],
        }

    async def fake_internal(method, path, *, tool, params=None, json_body=None, timeout=8.0):
        calls.append((method, path, params, json_body))
        return current[0], current[1]

    tools._internal_json_request = fake_internal
    tools.get_policy = get_policy
    try:
        current = (make_support("待发货"), None)
        out = json.loads(asyncio.run(tools.precheck_after_sale.ainvoke({
            "order_no": "SG20261220103000123", "after_sale_type": "仅退款",
        })))
        assert out["ok"] is True, out
        d = out["data"]
        assert d["decision"] == "eligible" and d["matched_rule_id"] == "AS-201", d
        assert d["policy_version"] == "2026-12-21.2"
        assert d["citation"] and d["guidance"]
        assert d["facts_used"]["order_status"] == "待发货"
        assert d["facts_used"]["after_sale_type"] == "REFUND_ONLY"
        assert d["facts_used"]["hours_since_receive"] is None
        assert d["full_order_required"] is True and d["items_provided"] is False
        assert calls[-1][0] == "POST" and calls[-1][1] == "/internal/aftersales/precheck"
        assert calls[-1][3] == {"orderNo": "SG20261220103000123", "afterSaleType": "REFUND_ONLY"}, calls[-1]

        # 已支付秒杀待发货仅退款：政策层 AS-201 eligible（对齐 Java 秒杀售后口径）
        current = (make_support("待发货", order_type=1), None)
        out = json.loads(asyncio.run(tools.precheck_after_sale.ainvoke({
            "order_no": "SG20261220103000123", "after_sale_type": "REFUND_ONLY",
        })))
        assert out["data"]["decision"] == "eligible" and out["data"]["matched_rule_id"] == "AS-201", out

        # 订单已有进行中的售后：预检直接返回 AS-003，不再显示可申请
        current = (make_support("待发货", after_sale_active=True), None)
        out = json.loads(asyncio.run(tools.precheck_after_sale.ainvoke({
            "order_no": "SG20261220103000123", "after_sale_type": "REFUND_ONLY",
        })))
        assert out["ok"] is True and out["data"]["decision"] == "ineligible", out
        assert out["data"]["matched_rule_id"] == "AS-003"
        assert "进行中的售后" in out["data"]["message"] and "进行中的售后" in out["data"]["guidance"]

        current = (make_support("已完成", receive_hours_ago=1, after_sale_type="RETURN_REFUND"), None)
        out = json.loads(asyncio.run(tools.precheck_after_sale.ainvoke({
            "order_no": "SG20261220103000123", "after_sale_type": "退货退款",
        })))
        assert out["data"]["decision"] == "eligible" and out["data"]["matched_rule_id"] == "AS-203", out
        assert out["data"]["decision_source"] == "java_precheck"
        assert 0.9 < out["data"]["facts_used"]["hours_since_receive"] < 1.2

        # 已完成普通订单未传 items：返回最大可退金额 + 可退明细，items_valid 未校验
        item_view = {"orderItemId": 1, "productId": 10, "productName": "耳机", "spec": "默认",
                     "price": 100.0, "purchasedQuantity": 2, "usedQuantity": 0,
                     "availableQuantity": 2, "requestedQuantity": None, "refundAmount": None}
        current = (make_support("已完成", receive_hours_ago=1, items=[item_view],
                                items_valid=None, max_refund_amount=100.0,
                                full_order_required=False, after_sale_type="RETURN_REFUND"), None)
        out = json.loads(asyncio.run(tools.precheck_after_sale.ainvoke({
            "order_no": "SG20261220103000123", "after_sale_type": "RETURN_REFUND",
        })))
        d = out["data"]
        assert d["decision"] == "eligible" and d["matched_rule_id"] == "AS-203"
        assert d["items_valid"] is None and d["max_refund_amount"] == 100.0
        assert d["items"][0]["productName"] == "耳机"

        # 传 items：product_id/spec 透传给 Java precheck，items_valid=true 时带出 apply_amount
        requested_view = dict(item_view, requestedQuantity=1, refundAmount=50.0)
        current = (make_support("已完成", receive_hours_ago=1, items=[requested_view],
                                items_valid=True, apply_amount=50.0,
                                full_order_required=False, after_sale_type="RETURN_REFUND"), None)
        out = json.loads(asyncio.run(tools.precheck_after_sale.ainvoke({
            "order_no": "SG20261220103000123", "after_sale_type": "RETURN_REFUND",
            "items": [{"product_id": 10, "spec": "默认", "quantity": 1}],
        })))
        d = out["data"]
        assert d["decision"] == "eligible" and d["matched_rule_id"] == "AS-203"
        assert d["items_valid"] is True and d["apply_amount"] == 50.0
        assert calls[-1][3]["items"] == [{"quantity": 1, "productId": 10, "spec": "默认"}], calls[-1][3]

        # 订单级政策 eligible 但 Java 商品行校验失败：最终必须 ineligible（商品行权威校验覆盖）
        current = (make_support("待发货", items=[requested_view], items_valid=False,
                                item_error_code=40016,
                                item_error_message="未发货/待收货订单仅支持整单申请仅退款",
                                items_provided=True, full_order_required=True), None)
        out = json.loads(asyncio.run(tools.precheck_after_sale.ainvoke({
            "order_no": "SG20261220103000123", "after_sale_type": "REFUND_ONLY",
            "items": [{"order_item_id": 1, "quantity": 1}],
        })))
        d = out["data"]
        assert d["decision"] == "ineligible" and d["reason_code"] == "AFTER_SALE_ITEM_INVALID", d
        assert d["matched_rule_id"] is None and d["order_policy_rule_id"] == "AS-201"
        assert "整单" in d["message"] and d["items_valid"] is False
        assert d["apply_amount"] is None

        current = (make_support("已完成", receive_hours_ago=169, after_sale_type="RETURN_REFUND"), None)
        out = json.loads(asyncio.run(tools.precheck_after_sale.ainvoke({
            "order_no": "SG20261220103000123", "after_sale_type": "RETURN_REFUND",
        })))
        assert out["ok"] is True and out["data"]["decision"] == "ineligible", out
        assert out["data"]["message"] == "不好意思，不允许退货"
        assert out["data"]["matched_rule_id"] == "AS-301"

        # 换货：统一调用 Java precheck（Java 元数据规则 AS-002 返回 ineligible），Python 不再自己判资格
        current = (make_support("已完成", receive_hours_ago=1, after_sale_type="EXCHANGE"), None)
        out = json.loads(asyncio.run(tools.precheck_after_sale.ainvoke({
            "order_no": "SG20261220103000123", "after_sale_type": "换货",
        })))
        assert out["data"]["decision"] == "ineligible" and out["data"]["matched_rule_id"] == "AS-002", out
        assert out["data"]["decision_source"] == "java_precheck"
        assert calls[-1][0] == "POST" and calls[-1][1] == "/internal/aftersales/precheck"
        assert calls[-1][3]["afterSaleType"] == "EXCHANGE", calls[-1]

        # Java 结论优先于 Python 本地政策（即使本地事实/规则会得出不同结论）
        current = (make_support(
            "待发货", java_decision="ineligible", java_reason="COMPLETED_WINDOW_EXCEEDED",
            java_matched="AS-301", java_message="Java 权威结论：已超时",
        ), None)
        out = json.loads(asyncio.run(tools.precheck_after_sale.ainvoke({
            "order_no": "SG20261220103000123", "after_sale_type": "REFUND_ONLY",
        })))
        assert out["data"]["decision"] == "ineligible"
        assert out["data"]["reason_code"] == "COMPLETED_WINDOW_EXCEEDED"
        assert out["data"]["matched_rule_id"] == "AS-301"
        assert out["data"]["message"] == "Java 权威结论：已超时"
        assert out["data"]["decision_source"] == "java_precheck"

        # 旧版 Java 缺少 decision/reasonCode：兼容回退 Python 政策并显式标注来源
        legacy = make_support("待发货")
        for field in ("decision", "reasonCode", "matchedRuleId", "matchedRuleTitle", "message",
                      "orderRuleId", "decisionSource"):
            legacy.pop(field, None)
        current = (legacy, None)
        out = json.loads(asyncio.run(tools.precheck_after_sale.ainvoke({
            "order_no": "SG20261220103000123", "after_sale_type": "REFUND_ONLY",
        })))
        assert out["data"]["decision"] == "eligible" and out["data"]["matched_rule_id"] == "AS-201", out
        assert out["data"]["decision_source"] == "python_policy_fallback", out

        # Java/Python 政策版本不一致：fail closed，不输出可能错配的解释
        current = (make_support("待发货", policy_version="1999-01-01"), None)
        out = json.loads(asyncio.run(tools.precheck_after_sale.ainvoke({
            "order_no": "SG20261220103000123", "after_sale_type": "REFUND_ONLY",
        })))
        assert out["ok"] is False and "版本不一致" in out["message"], out

        # 业务负向：Java 返回 40006 → not_found 透传；上游异常 → 兜底
        current = (None, {"error_code": "not_found", "message": "订单不存在或无权查看", "detail": "http=400 code=40006"})
        out = json.loads(asyncio.run(tools.precheck_after_sale.ainvoke({
            "order_no": "SG20261220103000123", "after_sale_type": "REFUND_ONLY",
        })))
        assert out["ok"] is False and out["error_code"] == "not_found" and "无权查看" in out["message"]
        current = (None, {"error_code": "upstream_error", "message": "x", "detail": "boom"})
        out = json.loads(asyncio.run(tools.precheck_after_sale.ainvoke({
            "order_no": "SG20261220103000123", "after_sale_type": "REFUND_ONLY",
        })))
        assert out["ok"] is False and out["error_code"] == "upstream_error"
        assert "订单查询暂时不可用" in out["message"]

        # 参数校验：非法订单号/类型/items 在 schema 层拒绝
        for bad in ({"order_no": "bad/../id", "after_sale_type": "REFUND_ONLY"},
                    {"order_no": "SG20261220103000123", "after_sale_type": "unknown"},
                    {"order_no": "SG20261220103000123", "after_sale_type": "REFUND_ONLY",
                     "items": [{"quantity": 1}]},
                    {"order_no": "SG20261220103000123", "after_sale_type": "REFUND_ONLY",
                     "items": [{"product_id": 1, "quantity": 0}]},
                    {"order_no": "SG20261220103000123", "after_sale_type": "REFUND_ONLY",
                     "items": "not-a-list"}):
            try:
                asyncio.run(tools.precheck_after_sale.ainvoke(bad))
                raise AssertionError(f"应校验失败: {bad}")
            except Exception as e:
                assert "ValidationError" in type(e).__name__ or "订单" in str(e) or "items" in str(e), e
    finally:
        tools._internal_json_request = real_internal
        tools.get_policy = real_policy

    # 别名归一化
    assert tools.PrecheckAfterSaleInput.model_validate(
        {"order_no": "SG1", "after_sale_type": "仅退款"}).after_sale_type == "REFUND_ONLY"
    assert tools.PrecheckAfterSaleInput.model_validate(
        {"order_no": "SG1", "after_sale_type": "return_refund"}).after_sale_type == "RETURN_REFUND"
    assert tools.PrecheckAfterSaleInput.model_validate(
        {"order_no": "SG1", "after_sale_type": "REFUND_ONLY", "items": []}).items is None
    print("OK precheck_after_sale 工具：Java 预检支撑调用、商品行/数量/金额、EXCHANGE、错误与参数校验")


def check_policy_search_tool():
    real_embed = tools.embed_model
    real_search = tools.search_policy_clauses
    real_policy = tools.get_policy
    captured = {}

    class FakeQueryEmbed:
        async def aembed_query(self, q):
            captured["query"] = q
            return [0.02] * 1024

    def fake_search(query_emb, policy_version, *, limit=3, min_score=0.0):
        captured.update({"policy_version": policy_version, "limit": limit, "min_score": min_score})
        return [{"rule_id": "AS-203", "policy_version": policy_version,
                 "title": "已完成订单 7×24 小时内可申请退货退款", "decision": "eligible",
                 "reason_code": "COMPLETED_RETURN_REFUND_ELIGIBLE",
                 "citation": "已完成普通订单在签收后 7×24 小时内可申请退货退款。",
                 "guidance": "去订单详情申请", "score": 0.88}]

    tools.embed_model = FakeQueryEmbed()
    tools.search_policy_clauses = fake_search
    tools.get_policy = get_policy
    try:
        out = json.loads(asyncio.run(tools.search_after_sale_policy.ainvoke({"query": "签收多久内能退"})))
        assert out["ok"] is True and out["data"]["policy_version"] == "2026-12-21.2", out
        assert out["data"]["clauses"][0]["rule_id"] == "AS-203"
        assert captured["policy_version"] == "2026-12-21.2"
        assert captured["query"] == "签收多久内能退"

        def raise_index(*a, **kw):
            raise policy_rag.PolicyIndexError("policy collection not built")

        tools.search_policy_clauses = raise_index
        out = json.loads(asyncio.run(tools.search_after_sale_policy.ainvoke({"query": "退货政策"})))
        assert out["ok"] is False and out["error_code"] == "upstream_error"
        assert "售后政策检索暂时不可用" in out["message"]

        tools.search_policy_clauses = lambda *a, **kw: []
        out = json.loads(asyncio.run(tools.search_after_sale_policy.ainvoke({"query": "退货政策"})))
        assert out["ok"] is False and out["error_code"] == "business_error"
    finally:
        tools.embed_model = real_embed
        tools.search_policy_clauses = real_search
        tools.get_policy = real_policy
    print("OK search_after_sale_policy 工具：query→embed→版本过滤检索、索引缺失/空结果错误语义")


# ---------------------------------------------------------------------------
# graph1 接入
# ---------------------------------------------------------------------------

class FakeStructuredLLM:
    def __init__(self, result):
        self.result = result
        self.calls = []

    async def ainvoke(self, messages):
        self.calls.append(messages)
        return self.result


class FakeResponderLLM:
    def __init__(self, text):
        self.text = text
        self.calls = []

    async def astream(self, messages):
        self.calls.append(messages)
        for i in range(0, len(self.text), 5):
            yield AIMessageChunk(content=self.text[i:i + 5])


class FakeTool:
    def __init__(self, fn):
        self.fn = fn
        self.calls = []

    async def ainvoke(self, args):
        self.calls.append(args)
        return self.fn(args)


class FakeFocusStore:
    def __init__(self):
        self.calls = []

    async def __call__(self, conversation_id, new_focus):
        self.calls.append((conversation_id, new_focus))
        return True


def run_graph(*, intent, plan, answer, fakes, focus=None, user_message="我的订单能退吗"):
    original = dict(node_mod.TOOL_BY_NAME)
    node_mod.TOOL_BY_NAME.clear()
    node_mod.TOOL_BY_NAME.update(fakes)
    parser = FakeStructuredLLM(intent)
    planner = FakeStructuredLLM(plan)
    responder = FakeResponderLLM(answer)
    store = FakeFocusStore()
    try:
        graph = build_graph(parser_llm=parser, planner_llm=planner,
                            responder_llm=responder, focus_store=store)
        out = asyncio.run(graph.ainvoke(
            {"messages": [HumanMessage(content=user_message)]},
            context={"focus": focus, "turn_id": 1, "conversation_id": 7, "deadline": 0.0},
        ))
    finally:
        node_mod.TOOL_BY_NAME.clear()
        node_mod.TOOL_BY_NAME.update(original)
    return out, planner, responder, store


class FakeHttpResponse:
    def __init__(self, status_code, body):
        self.status_code = status_code
        self._body = body

    def json(self):
        return self._body


def check_after_sale_query_tools():
    """售后进度只读工具：list_my_after_sales / get_after_sale_detail 的参数、调用、错误映射。"""
    real_internal = tools._internal_json_request
    calls = []
    page_data = {
        "items": [{
            "ticketNo": "AS202612210001", "orderNo": "SG20261220103000123",
            "afterSaleType": "RETURN_REFUND", "status": "RETURNING",
            "reasonCode": "NOT_WANTED", "reasonText": "不想要了",
            "selfReportedFacts": {"itemOpened": False},
            "applyAmount": 100.00, "refundAmount": None, "policyVersion": "2026-12-21.2",
            "returnCompany": "顺丰速运", "returnTrackingNo": "SF1234567890",
            "reviewRemark": "审核通过，请寄回", "items": [],
        }],
        "total": 1, "page": 1, "size": 5, "hasMore": False,
    }
    detail_data = dict(page_data["items"][0])

    async def fake_internal(method, path, *, tool, params=None, json_body=None, timeout=8.0):
        calls.append((tool, method, path, params, json_body))
        if path == "/internal/aftersales":
            return current[0], current[1]
        return current[0], current[1]

    tools._internal_json_request = fake_internal
    try:
        # list：默认参数归一 + 中文状态别名 + order_no/page/size 透传
        current = (page_data, None)
        out = json.loads(asyncio.run(tools.list_my_after_sales.ainvoke({})))
        assert out["ok"] is True and out["data"]["items"][0]["ticketNo"] == "AS202612210001", out
        assert calls[-1] == ("list_my_after_sales", "GET", "/internal/aftersales",
                             {"status": "all", "page": 1, "size": 5}, None), calls[-1]

        out = json.loads(asyncio.run(tools.list_my_after_sales.ainvoke({
            "status": "退货中", "order_no": "SG20261220103000123", "page": 0, "size": 100,
        })))
        assert out["ok"] is True
        assert calls[-1][3] == {"status": "RETURNING", "page": 1, "size": 20,
                                "orderNo": "SG20261220103000123"}, calls[-1][3]

        # 空列表是合法结果
        current = ({"items": [], "total": 0, "page": 1, "size": 5, "hasMore": False}, None)
        out = json.loads(asyncio.run(tools.list_my_after_sales.ainvoke({"status": "已退款"})))
        assert out["ok"] is True and out["data"]["items"] == [], out
        assert calls[-1][3]["status"] == "COMPLETED"

        # detail：成功 + 只读 GET /internal/aftersales/{ticketNo}
        current = (detail_data, None)
        out = json.loads(asyncio.run(tools.get_after_sale_detail.ainvoke({"ticket_no": "AS202612210001"})))
        assert out["ok"] is True and out["data"]["status"] == "RETURNING", out
        assert calls[-1][1:3] == ("GET", "/internal/aftersales/AS202612210001"), calls[-1]

        # 业务错误：40013 售后单不存在/无权查看 → not_found（_service_error 透传 Java 文案）
        current = (None, {"error_code": "not_found", "message": "售后单不存在或无权查看",
                          "detail": "aftersale http=400 code=40013"})
        out = json.loads(asyncio.run(tools.get_after_sale_detail.ainvoke({"ticket_no": "AS202612219999"})))
        assert out["ok"] is False and out["error_code"] == "not_found", out
        assert out["message"] == "售后单不存在或无权查看"

        # 上游异常：统一兜底，不透传内部细节
        current = (None, {"error_code": "upstream_error", "message": "transport",
                          "detail": "TimeoutException"})
        out = json.loads(asyncio.run(tools.get_after_sale_detail.ainvoke({"ticket_no": "AS202612210001"})))
        assert out["ok"] is False and out["error_code"] == "upstream_error"
        assert out["message"] == "售后详情查询暂时不可用，请稍后再试。"
        current = (None, {"error_code": "upstream_error", "message": "transport", "detail": "boom"})
        out = json.loads(asyncio.run(tools.list_my_after_sales.ainvoke({})))
        assert out["message"] == "售后记录查询暂时不可用，请稍后再试。"
    finally:
        tools._internal_json_request = real_internal

    # 40013 在解析层应映射为 not_found（与 40006 订单不存在一致）
    data, err = tools._parse_java_json_result(
        FakeHttpResponse(400, {"code": 40013, "message": "售后单不存在或无权查看", "data": None}),
        "aftersale",
    )
    assert data is None and err is not None and err["error_code"] == "not_found", err
    assert "无权查看" in err["message"]
    data, err = tools._parse_java_json_result(
        FakeHttpResponse(200, {"code": 40013, "message": "售后单不存在或无权查看", "data": None}),
        "aftersale",
    )
    assert data is None and err["error_code"] == "not_found"

    # 参数校验/别名
    assert tools.ListMyAfterSalesInput.model_validate({"status": "待审核"}).status == "PENDING_REVIEW"
    assert tools.ListMyAfterSalesInput.model_validate({"status": "all"}).status == "all"
    assert tools.ListMyAfterSalesInput.model_validate({"status": "all", "order_no": "  "}).order_no is None
    assert tools.ListMyAfterSalesInput.model_validate({"size": 0}).size == 5
    for bad in (
        {"status": "BAD"},
        {"status": "all", "order_no": "bad/../id"},
    ):
        try:
            tools.ListMyAfterSalesInput.model_validate(bad)
            raise AssertionError(f"应校验失败: {bad}")
        except ValidationError:
            pass
    for bad in ({}, {"ticket_no": ""}, {"ticket_no": "bad/../x"}):
        try:
            tools.GetAfterSaleDetailInput.model_validate(bad)
            raise AssertionError(f"应校验失败: {bad}")
        except ValidationError:
            pass
    print("OK 售后进度工具：list/get 参数归一、Java 接口调用、40013→not_found、上游兜底、契约校验")


def check_graph_after_sale_flows():
    precheck_data = {
        "policy_id": "after-sale", "policy_version": "2026-12-21.2",
        "decision": "eligible", "reason_code": "PENDING_SHIP_REFUND_ELIGIBLE",
        "message": "订单当前为待发货，支持整单仅退款。",
        "citation": "待发货普通订单可申请整单仅退款，无时间限制；提交后由平台审核，审核通过后订单取消并模拟退款完成。",
        "guidance": "可在「我的-订单」进入订单详情，点击「申请售后」提交整单仅退款申请；最终以实际提交时的系统审核为准。",
        "matched_rule_id": "AS-201", "matched_rule_title": "待发货订单可申请整单仅退款",
        "pending_rule_id": None, "missing_info": [],
        "facts_used": {"order_no": "SG20261220103000123", "order_status": "待发货",
                       "order_type": 0, "receive_time": None, "hours_since_receive": None,
                       "after_sale_type": "REFUND_ONLY"},
    }
    pre_tool = FakeTool(lambda args: tools._ok_result(precheck_data))
    out, planner, responder, store = run_graph(
        intent=Intent(goal="after_sale", normalized_query="查售后资格"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="precheck_after_sale",
                                  args={"order_no": "SG20261220103000123", "after_sale_type": "REFUND_ONLY"})]),
        answer="按当前售后政策预检，这笔待发货订单符合整单仅退款申请条件。预检结果仅供参考，最终以实际提交售后时的系统审核为准。您可在「我的-订单」进入订单详情点击「申请售后」提交。",
        fakes={"precheck_after_sale": pre_tool},
        user_message="订单 SG20261220103000123 能退吗？",
    )
    assert out["final_status"] == "SENT", out
    ev = out["evidence"][0]
    assert ev["kind"] == "after_sale_precheck" and ev["decision"] == "eligible", ev
    assert ev["matched_rule_id"] == "AS-201" and ev["policy_version"] == "2026-12-21.2"
    assert ev["facts_used"]["after_sale_type"] == "REFUND_ONLY"
    assert pre_tool.calls[0] == {"order_no": "SG20261220103000123", "after_sale_type": "REFUND_ONLY"}
    planner_payload = json.loads(planner.calls[0][1].content)
    assert planner_payload["recent_dialogue"][-1]["content"] == "订单 SG20261220103000123 能退吗？"
    assert len(store.calls) == 1

    # 规划器传入 items：参数经 schema 归一后原样传给工具，商品行校验失败证据/回答经硬校验
    item_data = dict(precheck_data)
    item_data.update({
        "decision": "ineligible", "reason_code": "AFTER_SALE_ITEM_INVALID",
        "message": "未发货/待收货订单仅支持整单申请仅退款",
        "matched_rule_id": None, "matched_rule_title": None, "order_policy_rule_id": "AS-201",
        "items": [{"orderItemId": 1, "productId": 2, "productName": "耳机", "spec": "默认",
                   "price": 100.0, "purchasedQuantity": 1, "usedQuantity": 0,
                   "availableQuantity": 1, "requestedQuantity": 1, "refundAmount": None}],
        "items_provided": True, "items_valid": False, "item_error_code": 40016,
        "item_error_message": "未发货/待收货订单仅支持整单申请仅退款",
        "full_order_required": True, "full_order_auto_selected": False,
        "apply_amount": None, "max_refund_amount": None,
    })
    item_tool = FakeTool(lambda args: tools._ok_result(item_data))
    out, _, _, _ = run_graph(
        intent=Intent(goal="after_sale", normalized_query="退一件耳机"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="precheck_after_sale",
                                  args={"order_no": "SG20261220103000123", "after_sale_type": "REFUND_ONLY",
                                        "items": [{"product_id": 2, "quantity": 1}]})]),
        answer="待发货订单只能整单申请仅退款，不能只退指定商品的一件。以上为预检结果，仅供参考，最终以实际提交售后时的系统审核为准。",
        fakes={"precheck_after_sale": item_tool},
        user_message="订单 SG20261220103000123 只想退一件耳机可以吗？",
    )
    assert out["final_status"] == "SENT", out
    assert item_tool.calls[0]["items"] == [{"product_id": 2, "quantity": 1}], item_tool.calls[0]
    assert out["evidence"][0]["decision"] == "ineligible"
    assert out["evidence"][0]["items_valid"] is False
    assert out["evidence"][0]["order_policy_rule_id"] == "AS-201"
    assert out["evidence"][0]["items"][0]["productName"] == "耳机"

    # 政策 RAG 咨询链路
    policy_data = {
        "policy_version": "2026-12-21.2", "query": "签收多久内能退",
        "clauses": [{"rule_id": "AS-203", "policy_version": "2026-12-21.2",
                     "title": "已完成订单 7×24 小时内可申请退货退款", "decision": "eligible",
                     "reason_code": "COMPLETED_RETURN_REFUND_ELIGIBLE",
                     "citation": "已完成普通订单在签收后 7×24 小时内（含边界）可申请退货退款。",
                     "guidance": "在订单详情点击「申请售后」。", "score": 0.9}],
    }
    pol_tool = FakeTool(lambda args: tools._ok_result(policy_data))
    out, _, _, _ = run_graph(
        intent=Intent(goal="after_sale", normalized_query="签收多久内能退"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="search_after_sale_policy", args={"query": "签收多久内能退"})]),
        answer="已完成订单需在签收后 7×24 小时内申请退货退款（含边界）。可在订单详情点击「申请售后」。",
        fakes={"search_after_sale_policy": pol_tool},
        user_message="签收多久内能退？",
    )
    assert out["final_status"] == "SENT", out
    ev = out["evidence"][0]
    assert ev["kind"] == "after_sale_policy" and ev["clauses"][0]["rule_id"] == "AS-203"
    assert pol_tool.calls[0] == {"query": "签收多久内能退"}

    # 售后进度列表链路：kind=after_sales，证据保留 Java 字段
    ticket = {
        "ticketNo": "AS202612210001", "orderNo": "SG20261220103000123",
        "afterSaleType": "RETURN_REFUND", "status": "RETURNING",
        "reasonCode": "NOT_WANTED", "reasonText": "不想要了",
        "selfReportedFacts": {"itemOpened": False},
        "applyAmount": 100.0, "refundAmount": None, "policyVersion": "2026-12-21.2",
        "returnCompany": "顺丰速运", "returnTrackingNo": "SF1234567890",
        "reviewRemark": "审核通过，请寄回",
        "items": [{"orderItemId": 1, "productId": 10, "productName": "耳机", "spec": "默认",
                   "price": 100.0, "quantity": 1, "refundAmount": 100.0}],
    }
    list_data = {"items": [ticket], "total": 1, "page": 1, "size": 5, "hasMore": False}
    list_tool = FakeTool(lambda args: tools._ok_result(list_data))
    out, _, _, _ = run_graph(
        intent=Intent(goal="after_sale", normalized_query="我的售后进度"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="list_my_after_sales", args={})]),
        answer="您有一张退货退款售后单，目前状态为退货中，回寄物流为顺丰速运 SF1234567890。",
        fakes={"list_my_after_sales": list_tool},
        user_message="我的退货审核通过了吗？",
    )
    assert out["final_status"] == "SENT", out
    ev = out["evidence"][0]
    assert ev["kind"] == "after_sales" and ev["after_sales"][0]["ticketNo"] == "AS202612210001", ev
    assert ev["after_sales"][0]["status"] == "RETURNING" and ev["total"] == 1
    assert list_tool.calls[0] == {"status": "all", "page": 1, "size": 5}, list_tool.calls

    # 售后单详情链路：kind=after_sale_detail
    detail_tool = FakeTool(lambda args: tools._ok_result(dict(ticket, status="APPROVED")))
    out, _, _, _ = run_graph(
        intent=Intent(goal="after_sale", normalized_query="查售后单 AS202612210001"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="get_after_sale_detail",
                                  args={"ticket_no": "AS202612210001"})]),
        answer="售后单 AS202612210001 已同意，请到「我的-我的售后」填写退货物流。",
        fakes={"get_after_sale_detail": detail_tool},
        user_message="售后单 AS202612210001 怎么样了？",
    )
    assert out["final_status"] == "SENT", out
    ev = out["evidence"][0]
    assert ev["kind"] == "after_sale_detail" and ev["after_sale"]["ticketNo"] == "AS202612210001", ev
    assert ev["after_sale"]["status"] == "APPROVED"
    assert detail_tool.calls[0] == {"ticket_no": "AS202612210001"}

    # 规划校验：precheck 缺 order_no / 非法类型 / policy query 为空 / 售后进度参数非法 → planner_invalid
    for step in (
        PlanStep(step_id="s1", tool="precheck_after_sale", args={"after_sale_type": "REFUND_ONLY"}),
        PlanStep(step_id="s1", tool="precheck_after_sale", args={"order_no": "SG1", "after_sale_type": "BAD"}),
        PlanStep(step_id="s1", tool="search_after_sale_policy", args={"query": "  "}),
        PlanStep(step_id="s1", tool="get_after_sale_detail", args={}),
        PlanStep(step_id="s1", tool="get_after_sale_detail", args={"ticket_no": "bad/../x"}),
        PlanStep(step_id="s1", tool="list_my_after_sales", args={"status": "BAD"}),
    ):
        out, _, responder, _ = run_graph(
            intent=Intent(goal="after_sale", normalized_query="售后"),
            plan=Plan(steps=[step]),
            answer="不应走到 responder",
            fakes={},
            user_message="售后",
        )
        assert out["final_status"] == "FAILED" and out["failure_code"] == "planner_invalid", (step, out)
        assert responder.calls == []

    # 工具注册/只读登记/prompt 与 schema 一致
    new_tools = [
        "search_after_sale_policy", "precheck_after_sale",
        "list_my_after_sales", "get_after_sale_detail",
    ]
    for name in new_tools:
        assert name in node_mod.TOOL_REGISTRY and name in node_mod.TOOL_BY_NAME, name
        assert name in node_mod.READ_ONLY_TOOLS, name
        assert name in PLANNER_PROMPT, name
    assert "after_sale" in node_mod._TOOL_REQUIRED_GOALS
    assert "after_sale" not in node_mod.NO_TOOL_GOALS and "after_sale" not in node_mod._NO_TOOL_GOALS
    for kind in ("after_sale_policy", "after_sale_precheck", "after_sales", "after_sale_detail"):
        assert kind in node_mod._POSITIVE_EVIDENCE_KINDS, kind
        assert kind in RESPONDER_PROMPT, kind
    for phrase in ("售后待审核", "退货中", "已退款", "已退货退款", "get_after_sale_detail", "list_my_after_sales"):
        assert phrase in RESPONDER_PROMPT or phrase in PLANNER_PROMPT, phrase
    assert "必须输出 steps=[]，不要调用任何工具" not in PLANNER_PROMPT
    tool_args = set(typing.get_args(PlanStep.model_fields["tool"].annotation))
    assert set(new_tools) <= tool_args
    assert "after_sale" in typing.get_args(Intent.model_fields["goal"].annotation)
    print("OK graph1 售后链路：预检/政策咨询证据、规划参数校验、after_sale 必须用工具、注册与 prompt 一致")


def check_policy_regression_suite():
    """金标集应覆盖主要状态/边界/版本/生效窗口，且评测器不能“永远绿”。"""
    from app.after_sale_policy_eval import (
        EvalExpected,
        PolicyEvalError,
        load_dataset,
        run_cases,
        run_regression,
    )

    dataset = load_dataset()
    assert dataset.schema_version == 1
    assert dataset.policy_under_test == "after_sale_policy.yaml"
    assert len(dataset.cases) >= 24, len(dataset.cases)
    categories = {c.category for c in dataset.cases}
    required_categories = {
        "pending_ship", "pending_receive", "completed_boundary", "missing_receive_time",
        "seckill", "exchange", "default_status", "active_after_sale", "missing_fact",
        "version_switch", "effective_window",
    }
    assert required_categories <= categories, required_categories - categories
    # 金标集必须覆盖待发货/待收货各类型、168h 边界、缺失事实、版本切换、未生效/过期
    ids = {c.id for c in dataset.cases}
    for expected_id in (
        "completed-refund-only-168h-boundary-eligible",
        "completed-refund-only-168-1h-over-ineligible",
        "completed-return-refund-168h-boundary-eligible",
        "completed-return-refund-168-1h-over-ineligible",
        "missing-order-status-need-info",
        "old-policy-active-after-sale-allowed-v1",
        "fixture-policy-expired-window",
    ):
        assert expected_id in ids, expected_id

    report = run_regression()
    assert report.total == len(dataset.cases), (report.total, len(dataset.cases))
    assert report.failed == 0 and report.passed == report.total, [
        (r.id, r.failures) for r in report.results if not r.passed
    ]

    # 防“评测器永远绿”：改坏期望字段必须判 FAIL
    bad_case = dataset.cases[0].model_copy(deep=True)
    bad_case.expected = EvalExpected(
        decision="ineligible", reason_code="BROKEN_EXPECTATION", matched_rule_id="AS-999",
    )
    bad_report = run_cases([bad_case], default_policy_file=dataset.policy_under_test)
    assert bad_report.failed == 1 and bad_report.results[0].passed is False, bad_report
    assert any("decision" in f for f in bad_report.results[0].failures), bad_report.results[0].failures

    # policy_file 必须限制在 app/policies 下
    escaped = dataset.cases[0].model_copy(deep=True)
    escaped.policy_file = "../../etc/passwd"
    try:
        run_cases([escaped], default_policy_file=dataset.policy_under_test)
        raise AssertionError("policy_file 越界应被拒绝")
    except PolicyEvalError as e:
        assert "policy_file" in str(e), e

    print(f"OK 售后政策回归金标集：{report.total} cases 全绿，分类覆盖 {len(categories)} 类，篡改期望可失败，policy_file 越界拒绝")


def check_after_sale_answer_guard():
    """售后回答硬校验：决策矛盾、字段泄露、未知规则/售后单号、免责声明、状态矛盾、未发生承诺。"""
    from app.graph1.after_sale_answer_guard import after_sale_answer_problems

    pre_ineligible = [{
        "kind": "after_sale_precheck", "decision": "ineligible",
        "message": "不好意思，不允许退货", "citation": "已完成订单需在签收后 7×24 小时内申请售后。",
        "guidance": "请联系平台人工客服。", "matched_rule_id": "AS-301", "missing_info": [],
    }]
    good = "这笔订单已超过签收后 7×24 小时，不符合申请条件，不好意思，不允许退货。以上为预检结果，仅供参考，最终以实际提交售后时的系统审核为准。"
    assert after_sale_answer_problems(good, pre_ineligible) == [], after_sale_answer_problems(good, pre_ineligible)
    bad = "这笔订单符合申请条件，已为您提交售后。"
    problems = after_sale_answer_problems(bad, pre_ineligible)
    assert any("precheck_decision_contradiction" in p for p in problems), problems
    assert any("missing_precheck_disclaimer" in p for p in problems), problems
    assert any("forbidden_promise:already_acted" in p for p in problems), problems
    assert any("backend_field_leak" in p for p in after_sale_answer_problems("请补充 order.receive_time。", pre_ineligible))
    assert any("forbidden_promise:guarantee" in p for p in after_sale_answer_problems(
        "这笔订单保证退款。以上为预检结果，仅供参考，最终以实际提交售后时的系统审核为准。", pre_ineligible))

    pre_eligible = [{
        "kind": "after_sale_precheck", "decision": "eligible", "matched_rule_id": "AS-203",
        "message": "订单已完成且签收未超过 7×24 小时，可申请退货退款。", "citation": "c", "guidance": "g",
        "missing_info": [],
    }]
    good_eligible = "按当前售后政策预检，这笔订单符合退货退款申请条件。以上为预检结果，仅供参考，最终以实际提交售后时的系统审核为准。"
    assert after_sale_answer_problems(good_eligible, pre_eligible) == [], after_sale_answer_problems(good_eligible, pre_eligible)
    assert any("precheck_decision_contradiction:eligible" in p for p in after_sale_answer_problems(
        "这笔订单不符合申请条件。以上为预检结果，仅供参考，最终以实际提交售后时的系统审核为准。", pre_eligible))

    pre_need = [{
        "kind": "after_sale_precheck", "decision": "need_info", "matched_rule_id": None,
        "message": "信息不足", "citation": "c", "guidance": "g", "missing_info": ["订单当前状态"],
    }]
    good_need = "还需要您补充订单当前状态。以上为预检结果，仅供参考，最终以实际提交售后时的系统审核为准。"
    assert after_sale_answer_problems(good_need, pre_need) == [], after_sale_answer_problems(good_need, pre_need)
    assert any("need_info_not_asked" in p for p in after_sale_answer_problems(
        "请先确认信息。以上为预检结果，仅供参考，最终以实际提交售后时的系统审核为准。", pre_need))

    policy_ev = [{"kind": "after_sale_policy", "policy_version": "2026-12-21.2",
                  "clauses": [{"rule_id": "AS-203"}, {"rule_id": "AS-301"}]}]
    assert after_sale_answer_problems("按 AS-203，已完成订单签收后 7×24 小时内可申请退货退款。", policy_ev) == []
    assert any("unknown_rule_id:AS-999" in p for p in after_sale_answer_problems(
        "按 AS-999 条款，可以退款。", policy_ev))

    list_ev = [{"kind": "after_sales", "after_sales": [{
        "ticketNo": "AS202612210001", "orderNo": "SG1", "afterSaleType": "RETURN_REFUND",
        "status": "RETURNING", "applyAmount": 100.0,
    }]}]
    assert after_sale_answer_problems("售后单 AS202612210001 目前退货中。", list_ev) == []
    p = after_sale_answer_problems("售后单 AS202612219999 已退款。", list_ev)
    assert any("unknown_ticket_no:AS202612219999" in x for x in p), p
    assert any("status_contradiction" in x for x in p), p
    detail_pending = [{"kind": "after_sale_detail", "after_sale": {
        "ticketNo": "AS202612210002", "status": "PENDING_REVIEW",
        "afterSaleType": "REFUND_ONLY", "applyAmount": 50.0,
    }}]
    p = after_sale_answer_problems("售后单 AS202612210002 已审核通过。", detail_pending)
    assert any("status_contradiction" in x for x in p), p

    # 图链路：命中硬校验 → fallback(after_sale_answer_invalid)，不把错误回答发给用户
    precheck_data = {
        "policy_id": "after-sale", "policy_version": "2026-12-21.2",
        "decision": "eligible", "reason_code": "PENDING_SHIP_REFUND_ELIGIBLE",
        "message": "订单当前为待发货，支持整单仅退款。", "citation": "c", "guidance": "g",
        "matched_rule_id": "AS-201", "matched_rule_title": "待发货订单可申请整单仅退款",
        "pending_rule_id": None, "missing_info": [],
        "items": [], "items_provided": False, "items_valid": None,
        "full_order_required": True, "full_order_auto_selected": True,
        "apply_amount": 190.0, "max_refund_amount": 190.0,
        "facts_used": {"order_no": "SG20261220103000123", "order_status": "待发货",
                       "order_type": 0, "receive_time": None, "paid_at": None,
                       "after_sale_active": False, "hours_since_receive": None,
                       "after_sale_type": "REFUND_ONLY", "items_requested": 0},
    }
    tool = FakeTool(lambda args: tools._ok_result(precheck_data))
    out, _, _, _ = run_graph(
        intent=Intent(goal="after_sale", normalized_query="查售后资格"),
        plan=Plan(steps=[PlanStep(step_id="s1", tool="precheck_after_sale",
                                  args={"order_no": "SG20261220103000123", "after_sale_type": "REFUND_ONLY"})]),
        answer="这笔订单符合申请条件，已为您提交售后。",
        fakes={"precheck_after_sale": tool},
        user_message="订单 SG20261220103000123 能退吗？",
    )
    assert out["final_status"] == "FAILED" and out["failure_code"] == "after_sale_answer_invalid", out
    assert "售后信息核验异常" in out["messages"][-1].content, out["messages"][-1].content
    print("OK 售后回答硬校验：决策矛盾/字段泄露/未知规则与单号/免责声明/need_info/状态矛盾/fallback")


def check_user_facing_missing_info():
    """用户补充信息必须说“缺什么中文信息”，不能把后端字段名/代码名原样展示给用户。"""
    from app.after_sale_rules import describe_missing_facts

    labels = describe_missing_facts(["order.receive_time", "request.after_sale_type", "order.unknown"])
    assert labels == ["订单签收时间", "售后类型（仅退款还是退货退款）", "其他订单信息"], labels
    assert all("." not in x and "_" not in x for x in labels), labels

    # 预检工具：need_info 结果只带 missing_info（中文），不返回 missing_fields 原始路径
    missing_policy = PolicyDocument.model_validate({
        "schema_version": 1, "policy_id": "t", "policy_version": "v1",
        "effective_from": "2026-01-01T00:00:00+08:00", "timezone": "Asia/Shanghai",
        "defaults": {"decision": "ineligible", "reason_code": "D", "message": "default"},
        "rules": [{
            "id": "R1", "title": "需要发货时间", "when": {"fact": "order.ship_time", "op": "eq", "value": "2026-12-20T10:00:00"},
            "decision": "eligible", "reason_code": "Y", "message": "yes", "citation": "c",
        }],
    })
    real_internal = tools._internal_json_request
    real_policy = tools.get_policy

    async def fake_internal(method, path, *, tool, params=None, json_body=None, timeout=8.0):
        return {
            "orderNo": "SG1", "status": "待发货", "orderType": 0, "shipTime": None,
            "receiveTime": None, "paidAt": None, "afterSaleActive": False,
            "fullOrderRequired": True, "itemsProvided": False,
            "fullOrderAutoSelected": True, "itemsValid": True,
            "itemErrorCode": None, "itemErrorMessage": None,
            "applyAmount": 10.0, "maxRefundAmount": 10.0, "items": [],
        }, None

    tools._internal_json_request = fake_internal
    tools.get_policy = lambda: missing_policy
    try:
        out = json.loads(asyncio.run(tools.precheck_after_sale.ainvoke({
            "order_no": "SG1", "after_sale_type": "REFUND_ONLY",
        })))
        assert out["ok"] is True, out
        d = out["data"]
        assert d["decision"] == "need_info", d
        assert d["missing_info"] == ["订单发货时间"], d
        assert "missing_fields" not in d, d
        dumped = json.dumps(d, ensure_ascii=False)
        assert "order.ship_time" not in dumped and "order_no" not in d.get("missing_info", []), dumped
        assert "订单发货时间" in d["message"] and "order.ship_time" not in d["message"], d["message"]
    finally:
        tools._internal_json_request = real_internal
        tools.get_policy = real_policy

    # 通用澄清文案：槽位名翻译成中文；歧义候选不用内部 id= 格式
    text = node_mod.build_clarify_text({"intent": {"clarification": {
        "needed": True, "missing": ["reference", "order_no", "after_sale_type", "budget", "商品名称"],
    }}}, None)
    for bad in ("reference", "order_no", "after_sale_type", "missing_fields"):
        assert bad not in text, (bad, text)
    for good in ("哪一款商品", "订单号", "仅退款还是退货退款", "预算范围", "商品名称"):
        assert good in text, (good, text)

    focus = {"current": {"items": [{"id": 101, "name": "真无线耳机"}]}}
    text = node_mod.build_clarify_text({"intent": {"references": [{"ambiguous": True}]}}, focus)
    assert "您指的是下面哪一款？" in text and "1. 真无线耳机" in text, text
    assert "id=" not in text and "101" not in text, text

    # prompt 约束：parser 不写后端字段名；responder 禁止输出字段名且只使用 missing_info
    assert "禁止写后端字段名" in PARSER_PROMPT
    assert "missing_fields" in RESPONDER_PROMPT and "missing_info" in RESPONDER_PROMPT
    assert "禁止把后端字段名" in RESPONDER_PROMPT
    assert "列出 missing_fields" not in RESPONDER_PROMPT
    # 订单证据中的售后摘要字段要在回答中如实转述，但不能原样输出字段名
    assert "afterSaleStatusText" in RESPONDER_PROMPT and "afterSaleActive" in RESPONDER_PROMPT
    print("OK 用户补充信息表达：missing_info 中文信息项、澄清槽位翻译、歧义候选无 id、prompt 禁字段名")


if __name__ == "__main__":
    check_policy_schema_and_loading()
    check_policy_v1_matrix()
    check_policy_clause_documents()
    check_policy_search_helper()
    check_policy_milvus_lite_integration()
    check_precheck_tool()
    check_policy_search_tool()
    check_after_sale_query_tools()
    check_graph_after_sale_flows()
    check_policy_regression_suite()
    check_after_sale_answer_guard()
    check_user_facing_missing_info()
    print("售后政策规则/RAG/工具/图链路自检全部通过")
