# -*- coding: utf-8 -*-
"""Milvus 语义记忆层自检：集合 schema/向量写入检索/用户过滤/删除、摘要安全、召回回表校验、写入链路、渲染。"""
import asyncio
import os
import shutil
import sys
import tempfile
import types
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "scripts"))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

from langchain_core.messages import AIMessage, HumanMessage  # noqa: E402
from pymilvus import MilvusClient  # noqa: E402

from app.context import user_id_var  # noqa: E402
from app import semantic_memory as sm  # noqa: E402
from app.prompts.blocks import render_memories_block  # noqa: E402


class FakeEmbed:
    async def aembed_query(self, query):
        return [0.01] * sm.EMBED_DIM


def check_milvus_collection_roundtrip():
    tmpdir = tempfile.mkdtemp(prefix="user_memory_milvus_")
    db_path = os.path.join(tmpdir, "milvus.db")
    client = MilvusClient(uri=db_path)
    old_get = sm.get_milvus
    sm.get_milvus = lambda: client
    vec = [0.01] * sm.EMBED_DIM
    try:
        sm._upsert_memory_vector("101", 9001, "conversation_summary",
                                 "用户偏好中度烘焙咖啡豆", "conversation:1:turn:1", vec)
        sm._upsert_memory_vector("102", 9002, "conversation_summary",
                                 "其他用户的记忆", "conversation:2:turn:1", vec)
        hits = sm._search_milvus(9001, vec, 5)
        assert hits and str(hits[0]["id"]) == "101", hits
        assert sm._search_milvus(9002, vec, 5)[0]["id"] == "102"
        assert all(str(h["id"]) != "102" for h in sm._search_milvus(9001, vec, 5)), "必须按 user_id 过滤"
        sm._delete_user_vectors(9001)
        assert sm._search_milvus(9001, vec, 5) == [], "清除后当前用户向量应消失"
        assert sm._search_milvus(9002, vec, 5), "不能清除其他用户向量"
    finally:
        sm.get_milvus = old_get
        client.close()
        shutil.rmtree(tmpdir, ignore_errors=True)
    print("OK Milvus user_memories：schema/upsert/用户过滤/删除 实测通过（临时 Milvus Lite）")


def check_render_memories_block():
    block = render_memories_block([
        {"content": "用户偏好中度烘焙咖啡豆", "score": 0.82},
        {"content": "用户上次为父亲挑礼物", "score": 0.61},
        {"content": "", "score": 0.9},
    ])
    assert "语义记忆片段" in block and "用户偏好中度烘焙咖啡豆" in block
    assert "当前用户消息与本段冲突时" in block and "不是绝对事实" in block
    assert render_memories_block(None) == "" and render_memories_block([]) == ""
    print("OK 语义记忆渲染：只注入有效片段、标注非当前用户发言/当前消息优先/不触发工具")


def check_search_resolve_pipeline():
    calls = []
    old_embed, old_search, old_internal = sm.embed_model, sm._search_milvus, sm._internal_json_request

    async def fake_internal(method, path, *, tool, params=None, json_body=None, timeout=8.0):
        calls.append((method, path, tool, json_body, timeout))
        if tool == "memory_resolve":
            return [{"id": 101, "content": "用户偏好中度烘焙咖啡豆",
                     "memoryType": "conversation_summary", "sourceId": "conversation:1:turn:1"}], None
        return None, {"error_code": "upstream_error", "message": "boom", "detail": "boom"}

    sm.embed_model = FakeEmbed()
    sm._search_milvus = lambda uid, vec, limit: [
        {"id": "101", "score": 0.82},
        {"id": "102", "score": 0.20},  # 低于阈值
        {"id": "103", "score": 0.70},  # Java 已删除/非当前用户，resolve 不返回
    ]
    sm._internal_json_request = fake_internal
    token = user_id_var.set(9001)
    try:
        out = asyncio.run(sm.search_user_memories("还是按上次那个口味", timeout=2, min_score=0.5))
        assert len(out) == 1 and out[0]["id"] == 101, out
        assert out[0]["content"] == "用户偏好中度烘焙咖啡豆"
        assert out[0]["score"] == 0.82
        resolve = [c for c in calls if c[2] == "memory_resolve"]
        assert resolve and resolve[0][1] == "/internal/profile/memories/resolve"
        assert resolve[0][3] == {"ids": [101, 103]}, resolve  # 低分 102 不参与回表

        # Java 回表失败：宁可不注入，也不信任可能已删除的向量
        async def resolve_error(*args, **kwargs):
            return None, {"error_code": "upstream_error", "message": "down", "detail": "down"}
        sm._internal_json_request = resolve_error
        out = asyncio.run(sm.search_user_memories("还是按上次那个口味", timeout=2, min_score=0.5))
        assert out == [], out
        # 当前用户消息 query 为空/无 user_id 降级
        assert asyncio.run(sm.search_user_memories(" ", timeout=2)) == []
        user_id_var.set(None)
        assert asyncio.run(sm.search_user_memories("咖啡豆", timeout=2)) == []
    finally:
        user_id_var.reset(token)
        sm.embed_model, sm._search_milvus, sm._internal_json_request = old_embed, old_search, old_internal
    print("OK 语义召回：Milvus 候选 → Java resolve 回表过滤未激活/已删除 → 阈值/空 query/失败降级")


def check_write_pipeline_and_safety():
    calls = []
    upserts = []
    old_sum, old_embed, old_internal, old_upsert = (
        sm.summarize_turn, sm.embed_model, sm._internal_json_request, sm._upsert_memory_vector,
    )

    async def fake_summarize(user_msg, assistant_msg):
        return {"content": "用户偏好中度烘焙咖啡豆，常用于为父亲选购礼物。", "memory_type": "preference_note"}

    async def fake_internal(method, path, *, tool, params=None, json_body=None, timeout=8.0):
        calls.append((method, path, tool, json_body, timeout))
        if tool == "memory_write":
            return {"id": 42, "content": json_body["content"], "memoryType": json_body["memoryType"],
                    "sourceId": json_body["sourceId"]}, None
        return None, {"error_code": "upstream_error", "message": "x", "detail": "x"}

    def fake_upsert(memory_id, user_id, memory_type, content, source_id, vector):
        upserts.append((memory_id, user_id, memory_type, content, source_id, len(vector)))
        return True

    sm.summarize_turn = fake_summarize
    sm.embed_model = FakeEmbed()
    sm._internal_json_request = fake_internal
    sm._upsert_memory_vector = fake_upsert
    try:
        msgs = [
            HumanMessage(content="我平时喜欢中度烘焙咖啡豆，给爸爸买礼物"),
            AIMessage(content="好的，已为您记录偏好，之后可以按这个方向推荐。"),
        ]
        result = asyncio.run(sm.write_semantic_memory(7, 9001, msgs, 5))
        assert result and result["id"] == "42", result
        assert calls and calls[0][2] == "memory_write"
        body = calls[0][3]
        assert body["sourceId"] == "conversation:7:turn:5"
        assert body["content"] == "用户偏好中度烘焙咖啡豆，常用于为父亲选购礼物。"
        assert body["memoryType"] == "preference_note"
        assert upserts == [("42", 9001, "preference_note",
                            "用户偏好中度烘焙咖啡豆，常用于为父亲选购礼物。",
                            "conversation:7:turn:5", sm.EMBED_DIM)], upserts

        # 审批确认文本不生成记忆（不把“确认执行”当对话摘要）
        calls.clear(); upserts.clear()
        approval_msgs = [HumanMessage(content="确认执行"), AIMessage(content="售后单已取消。")]
        assert asyncio.run(sm.write_semantic_memory(7, 9001, approval_msgs, 6)) is None
        assert calls == [] and upserts == []

        # 摘要含敏感信息：丢弃（恢复真实 summarize_turn，用 fake LLM 返回含手机号的摘要）
        old_llm = sm._get_summary_llm
        sm.summarize_turn = old_sum

        class FakeLLM:
            async def ainvoke(self, messages):
                return types.SimpleNamespace(worth_remembering=True,
                                             memory_type="conversation_summary",
                                             content="用户手机号 13800000000，喜欢咖啡豆")
        sm._get_summary_llm = lambda: FakeLLM()
        try:
            assert asyncio.run(sm.summarize_turn("我手机13800000000喜欢咖啡", "好的")) is None
        finally:
            sm._get_summary_llm = old_llm

        # 不值得记忆：不写 Java/不写 Milvus
        async def fake_none(user_msg, assistant_msg):
            return None

        sm.summarize_turn = fake_none
        calls.clear()
        assert asyncio.run(sm.write_semantic_memory(7, 9001, msgs, 7)) is None
        assert calls == []
    finally:
        sm.summarize_turn, sm.embed_model, sm._internal_json_request, sm._upsert_memory_vector = (
            old_sum, old_embed, old_internal, old_upsert,
        )
    print("OK 语义写入：摘要 → Java 元数据幂等落库 → 向量 Milvus；审批文本/无价值/敏感信息不写入")


def check_memory_vector_sync_retry_helper():
    """P2：Java 重试任务调用 sync_memory_vector 时应幂等补齐向量；失败返回 False 可继续重试。"""
    old_embed, old_upsert = sm.embed_model, sm._upsert_memory_vector
    upserts = []

    class BadEmbed:
        async def aembed_query(self, query):
            raise TimeoutError("embed down")

    def fake_upsert(memory_id, user_id, memory_type, content, source_id, vector):
        upserts.append((memory_id, user_id, memory_type, content, source_id, len(vector)))
        return True

    sm.embed_model = FakeEmbed()
    sm._upsert_memory_vector = fake_upsert
    try:
        assert asyncio.run(sm.sync_memory_vector(
            "42", 9001, "preference_note", "用户偏好中度烘焙咖啡豆", "conversation:7:turn:5")) is True
        assert upserts == [("42", 9001, "preference_note", "用户偏好中度烘焙咖啡豆",
                            "conversation:7:turn:5", sm.EMBED_DIM)], upserts
        sm.embed_model = BadEmbed()
        assert asyncio.run(sm.sync_memory_vector(
            "42", 9001, "preference_note", "用户偏好中度烘焙咖啡豆", "conversation:7:turn:5")) is False
    finally:
        sm.embed_model, sm._upsert_memory_vector = old_embed, old_upsert
    print("OK 语义记忆向量重试 helper：成功幂等 upsert、embedding 失败返回 False 交由 Java 退避重试")


def check_memory_context_access():
    # 语义记忆写/读均依赖 user_id 上下文；清除接口使用显式 userId
    old_delete = sm._delete_user_vectors
    deleted = []
    sm._delete_user_vectors = lambda uid: deleted.append(uid) or True
    try:
        assert asyncio.run(sm.clear_user_memories(9001)) is True
        assert deleted == [9001]
    finally:
        sm._delete_user_vectors = old_delete
    print("OK 语义记忆清除：按 user_id 删除 Milvus 用户向量")


def main():
    check_milvus_collection_roundtrip()
    check_render_memories_block()
    check_search_resolve_pipeline()
    check_write_pipeline_and_safety()
    check_memory_vector_sync_retry_helper()
    check_memory_context_access()
    print("Milvus 语义记忆层自检全部通过")


if __name__ == "__main__":
    main()
