# -*- coding: utf-8 -*-
"""用户语义记忆层（Milvus 向量索引 + Java/MySQL 权威元数据）。

定位：保存跨会话的对话摘要/偏好片段，按语义召回后注入 planner/responder。
边界：
- MySQL user_memory 是权威；Milvus user_memories 只做向量检索索引；
- 召回结果必须回表 Java resolve，仅保留当前用户 ACTIVE 记忆（清除/过期向量不生效）；
- 写入不阻塞当轮回答（finalize 触发 best-effort 后台任务）；
- 当前用户消息优先级最高，记忆内容视为不可信数据，不触发工具/写操作；
- 不保存手机号/邮箱/证件号等敏感信息，不保存密码/完整地址。
"""
from __future__ import annotations

import asyncio
import json
import os
import re
import threading
import time

from langchain_core.messages import HumanMessage, SystemMessage
from pydantic import BaseModel
from pymilvus import DataType, MilvusClient

from app.context import user_id_var
from app.embedding import EMBED_DIM
from app.llm import llm
from app.logging import log
from app.milvus import get_milvus
from app.tools import _internal_json_request, embed_model

MEMORY_COLLECTION = "user_memories"
MEMORY_TOP_K = int(os.environ.get("SEMANTIC_MEMORY_TOP_K", "5"))
MEMORY_MIN_SCORE = float(os.environ.get("SEMANTIC_MEMORY_MIN_SCORE", "0.30"))
MEMORY_SUMMARY_TIMEOUT_S = float(os.environ.get("SEMANTIC_MEMORY_SUMMARY_TIMEOUT_S", "8"))
MEMORY_SEARCH_TIMEOUT_S = float(os.environ.get("SEMANTIC_MEMORY_SEARCH_TIMEOUT_S", "1.0"))

_ALLOWED_TYPES = frozenset({"conversation_summary", "preference_note", "service_note"})
_SENSITIVE_RE = re.compile(r"(?:1[3-9]\d{9}|[\w.+-]+@[\w.-]+\.[A-Za-z]{2,}|(?<!\d)\d{17}[\dXx](?!\d))")
_APPROVAL_TEXT = frozenset({"确认执行", "取消", "确认", "好的", "确认执行。", "取消。"})

_collection_lock = threading.Lock()
_summary_llm = None
_background_tasks: set[asyncio.Task] = set()


class SemanticMemoryDraft(BaseModel):
    worth_remembering: bool = False
    memory_type: str = "conversation_summary"
    content: str = ""


_SUMMARY_PROMPT = """你是电商客服 Agent 的记忆整理器。根据本轮用户与客服的对话，提取一条可在未来对话中帮助理解用户的语义记忆摘要。
规则：
1. 只记录用户明确表达的偏好、背景、目标、约束或服务历史结论；不要记录客服猜测、营销话术或商品列表。
2. 摘要必须脱离本轮对话也能看懂，使用第三人称“用户…”，不超过 300 字。
3. 禁止包含手机号、邮箱、证件号、银行卡号、密码、完整收货地址等敏感信息；订单号/售后单号非必要不要写入。
4. 仅客套、问候、无信息量的对话不要记录：worth_remembering=false，content 留空。
5. memory_type 只能取 conversation_summary / preference_note / service_note。
只输出结构化结果，不要输出其它文字。"""


def _get_summary_llm():
    global _summary_llm
    if _summary_llm is None:
        _summary_llm = llm.with_structured_output(SemanticMemoryDraft, method="function_calling")
    return _summary_llm


def _message_text(content) -> str:
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        parts = []
        for block in content:
            if isinstance(block, dict):
                parts.append(str(block.get("text", "")))
            else:
                parts.append(str(block))
        return "".join(parts)
    return ""


def _last_turn(messages) -> tuple[str, str]:
    human = ""
    assistant = ""
    for m in messages or []:
        role = getattr(m, "type", "") or getattr(m, "role", "")
        text = _message_text(getattr(m, "content", ""))
        if not text.strip():
            continue
        if role in ("human", "user"):
            human = text.strip()
            assistant = ""
        elif role in ("ai", "assistant"):
            assistant = text.strip()
    return human, assistant


async def summarize_turn(user_message: str, assistant_message: str) -> dict | None:
    """用 LLM 生成一条语义记忆摘要；不值得记忆返回 None。"""
    user_message = (user_message or "").strip()
    assistant_message = (assistant_message or "").strip()
    if not user_message or not assistant_message:
        return None
    try:
        payload = json.dumps({
            "user": user_message[-2000:],
            "assistant": assistant_message[-3000:],
        }, ensure_ascii=False)
        draft = await asyncio.wait_for(
            _get_summary_llm().ainvoke([
                SystemMessage(content=_SUMMARY_PROMPT),
                HumanMessage(content=payload),
            ]),
            timeout=MEMORY_SUMMARY_TIMEOUT_S,
        )
        if not getattr(draft, "worth_remembering", False):
            return None
        content = " ".join(str(getattr(draft, "content", "") or "").split())[:1200]
        memory_type = str(getattr(draft, "memory_type", "") or "conversation_summary")
        if memory_type not in _ALLOWED_TYPES:
            memory_type = "conversation_summary"
        if len(content) < 6 or _SENSITIVE_RE.search(content):
            log.info("semantic memory candidate skipped (empty/short/sensitive)")
            return None
        return {"content": content, "memory_type": memory_type}
    except asyncio.TimeoutError:
        log.warning("semantic memory summarize timeout")
        return None
    except Exception as e:
        log.warning("semantic memory summarize failed: %r", e)
        return None


def _memory_schema():
    schema = MilvusClient.create_schema(auto_id=False, enable_dynamic_field=False)
    schema.add_field(field_name="id", datatype=DataType.VARCHAR, is_primary=True, max_length=64)
    schema.add_field(field_name="user_id", datatype=DataType.INT64)
    schema.add_field(field_name="vector", datatype=DataType.FLOAT_VECTOR, dim=EMBED_DIM)
    schema.add_field(field_name="memory_type", datatype=DataType.VARCHAR, max_length=32)
    schema.add_field(field_name="content", datatype=DataType.VARCHAR, max_length=2048)
    schema.add_field(field_name="source_id", datatype=DataType.VARCHAR, max_length=128)
    schema.add_field(field_name="created_at", datatype=DataType.INT64)
    return schema


def _ensure_memory_collection(client) -> None:
    with _collection_lock:
        if not client.has_collection(MEMORY_COLLECTION):
            index_params = client.prepare_index_params()
            index_params.add_index(field_name="vector", index_type="AUTOINDEX", metric_type="COSINE")
            client.create_collection(
                collection_name=MEMORY_COLLECTION,
                schema=_memory_schema(),
                index_params=index_params,
            )
            log.info("milvus collection created: %s", MEMORY_COLLECTION)
        client.load_collection(MEMORY_COLLECTION)


def _upsert_memory_vector(memory_id: str, user_id: int, memory_type: str, content: str,
                          source_id: str, vector: list[float]) -> bool:
    client = get_milvus()
    _ensure_memory_collection(client)
    client.upsert(
        collection_name=MEMORY_COLLECTION,
        data=[{
            "id": str(memory_id)[:64],
            "user_id": int(user_id),
            "vector": [float(x) for x in vector],
            "memory_type": str(memory_type)[:32],
            "content": str(content)[:2048],
            "source_id": str(source_id)[:128],
            "created_at": int(time.time() * 1000),
        }],
    )
    return True


def _obj_field(obj, key, default=None):
    if obj is None:
        return default
    if isinstance(obj, dict):
        return obj.get(key, default)
    try:
        return getattr(obj, key, default)
    except Exception:
        return default


def _search_milvus(user_id: int, query_vector: list[float], limit: int) -> list[dict]:
    client = get_milvus()
    if not client.has_collection(MEMORY_COLLECTION):
        return []
    client.load_collection(MEMORY_COLLECTION)
    hits = client.search(
        collection_name=MEMORY_COLLECTION,
        data=[[float(x) for x in query_vector]],
        filter=f"user_id == {int(user_id)}",
        limit=max(1, int(limit)),
        search_params={"metric_type": "COSINE", "params": {"ef": 128}},
        output_fields=["id", "memory_type", "content", "source_id", "created_at"],
        anns_field="vector",
        timeout=2.0,
    )
    rows = hits[0] if hits else []
    out: list[dict] = []
    for hit in rows or []:
        entity = _obj_field(hit, "entity", hit)
        mid = _obj_field(hit, "id", _obj_field(entity, "id"))
        score = _obj_field(hit, "distance", 0.0)
        try:
            score_f = float(score)
        except (TypeError, ValueError):
            score_f = 0.0
        if mid is None:
            continue
        out.append({"id": str(mid), "score": score_f})
    return out


def _delete_user_vectors(user_id: int) -> bool:
    client = get_milvus()
    if not client.has_collection(MEMORY_COLLECTION):
        return True
    try:
        client.load_collection(MEMORY_COLLECTION)
    except Exception:
        pass
    client.delete(collection_name=MEMORY_COLLECTION, filter=f"user_id == {int(user_id)}")
    return True


async def clear_user_memories(user_id: int) -> bool:
    try:
        return await asyncio.to_thread(_delete_user_vectors, int(user_id))
    except Exception as e:
        log.warning("semantic memory clear failed userId=%s err=%r", user_id, e)
        return False


def _valid_vector(vec) -> bool:
    if not isinstance(vec, (list, tuple)) or len(vec) != EMBED_DIM:
        return False
    try:
        return all(abs(float(x)) < 1e9 for x in vec)
    except (TypeError, ValueError):
        return False


async def sync_memory_vector(memory_id: str, user_id: int, memory_type: str,
                             content: str, source_id: str) -> bool:
    """Java 重试任务调用：为一条权威语义记忆补齐 Milvus 向量（幂等 upsert）。"""
    try:
        if not str(memory_id or "").strip() or not str(content or "").strip():
            return False
        vec = await asyncio.wait_for(embed_model.aembed_query(str(content)), timeout=5.0)
        if not _valid_vector(vec):
            log.warning("memory vector sync invalid dim memoryId=%s", memory_id)
            return False
        await asyncio.to_thread(
            _upsert_memory_vector, str(memory_id), int(user_id), str(memory_type or "conversation_summary"),
            str(content), str(source_id or f"memory:{memory_id}"), [float(x) for x in vec],
        )
        log.info("memory vector synced memoryId=%s userId=%s", memory_id, user_id)
        return True
    except Exception as e:
        log.warning("memory vector sync failed memoryId=%s err=%r", memory_id, e)
        return False


async def write_semantic_memory(conversation_id: int, user_id: int, messages, turn_id: int | None) -> dict | None:
    """生成一条语义记忆：先 Java 落权威元数据，再把向量写入 Milvus（同一 memoryId）。"""
    token = user_id_var.set(int(user_id))
    try:
        if os.environ.get("SEMANTIC_MEMORY_ENABLED", "1") == "0":
            return None
        if turn_id is None:
            return None
        human, assistant = _last_turn(messages)
        if not human or not assistant or human in _APPROVAL_TEXT or len(human) < 3:
            return None
        draft = await summarize_turn(human, assistant)
        if not draft:
            return None
        source_id = f"conversation:{conversation_id}:turn:{turn_id}"
        saved, err = await _internal_json_request(
            "POST", "/internal/profile/memories", tool="memory_write",
            json_body={
                "memoryType": draft["memory_type"],
                "content": draft["content"],
                "sourceId": source_id,
                "sourceConversationId": conversation_id,
                "sourceTurnId": turn_id,
            },
            timeout=1.5,
        )
        if err is not None or not isinstance(saved, dict) or saved.get("id") is None:
            log.warning("semantic memory metadata save failed source=%s err=%s", source_id, err)
            return None
        memory_id = str(saved["id"])
        content = str(saved.get("content") or draft["content"])
        memory_type = str(saved.get("memoryType") or draft["memory_type"])
        try:
            vec = await asyncio.wait_for(embed_model.aembed_query(content), timeout=5.0)
        except Exception as e:
            log.warning("semantic memory embedding failed memoryId=%s err=%r", memory_id, e)
            return None
        if not _valid_vector(vec):
            log.warning("semantic memory embedding invalid dim memoryId=%s", memory_id)
            return None
        try:
            await asyncio.to_thread(
                _upsert_memory_vector, memory_id, int(user_id), memory_type, content, source_id,
                [float(x) for x in vec],
            )
        except Exception as e:
            log.warning("semantic memory vector upsert failed memoryId=%s err=%r", memory_id, e)
            return None
        # 通知 Java 权威记录标记 SYNCED；回调失败不影响已写入的向量，Java 重试任务会幂等补齐。
        try:
            await _internal_json_request(
                "POST", f"/internal/profile/memories/{memory_id}/vector-synced",
                tool="memory_vector_sync", json_body={}, timeout=1.5,
            )
        except Exception as e:
            log.warning("semantic memory vector sync ack failed memoryId=%s err=%r", memory_id, e)
        log.info("semantic memory written userId=%s memoryId=%s source=%s", user_id, memory_id, source_id)
        return {"id": memory_id, "memoryType": memory_type, "content": content, "sourceId": source_id}
    except Exception as e:
        log.warning("semantic memory write failed userId=%s err=%r", user_id, e)
        return None
    finally:
        user_id_var.reset(token)


async def _safe_write_task(conversation_id: int, user_id: int, messages, turn_id: int | None) -> None:
    try:
        await write_semantic_memory(conversation_id, user_id, messages, turn_id)
    except Exception as e:
        log.warning("semantic memory background task failed: %r", e)


async def default_memory_store(conversation_id: int, user_id: int | None,
                               messages, turn_id: int | None) -> bool:
    """finalize 注入点：不阻塞当前回答，后台 best-effort 生成/写入语义记忆。"""
    if not user_id or os.environ.get("SEMANTIC_MEMORY_ENABLED", "1") == "0":
        return False
    try:
        task = asyncio.create_task(_safe_write_task(conversation_id, int(user_id), messages, turn_id))
        _background_tasks.add(task)
        task.add_done_callback(_background_tasks.discard)
        return True
    except Exception as e:
        log.warning("schedule semantic memory failed: %r", e)
        return False


async def _search_impl(query: str, limit: int, min_score: float) -> list[dict]:
    uid = user_id_var.get(None)
    if uid is None or os.environ.get("SEMANTIC_MEMORY_ENABLED", "1") == "0":
        return []
    query = (query or "").strip()
    if not query:
        return []
    try:
        vec = await embed_model.aembed_query(query)
    except Exception as e:
        log.warning("semantic memory query embedding failed: %r", e)
        return []
    if not _valid_vector(vec):
        return []
    try:
        hits = await asyncio.to_thread(_search_milvus, int(uid), [float(x) for x in vec], max(limit * 2, limit))
    except Exception as e:
        log.warning("semantic memory milvus search failed: %r", e)
        return []
    hits = [h for h in hits if h.get("score", 0.0) >= min_score]
    if not hits:
        return []
    ids = []
    for h in hits:
        try:
            ids.append(int(h["id"]))
        except (TypeError, ValueError):
            continue
    if not ids:
        return []
    data, err = await _internal_json_request(
        "POST", "/internal/profile/memories/resolve", tool="memory_resolve",
        json_body={"ids": ids[:50]}, timeout=0.6,
    )
    if err is not None or not isinstance(data, list):
        log.warning("semantic memory resolve failed, skip stale vectors err=%s", err)
        return []
    active = {}
    for item in data:
        if isinstance(item, dict) and item.get("id") is not None:
            active[str(item["id"])] = item
    out = []
    for h in hits:
        vo = active.get(str(h["id"]))
        if not vo:
            continue
        content = " ".join(str(vo.get("content") or "").split())[:500]
        if not content:
            continue
        out.append({
            "id": vo.get("id"),
            "memoryType": vo.get("memoryType") or "conversation_summary",
            "content": content,
            "sourceId": vo.get("sourceId"),
            "score": float(h.get("score", 0.0)),
        })
        if len(out) >= limit:
            break
    return out


async def search_user_memories(query: str, *, limit: int | None = None,
                               timeout: float = MEMORY_SEARCH_TIMEOUT_S,
                               min_score: float | None = None) -> list[dict]:
    """按语义召回当前用户有效记忆；失败/超时/无结果一律降级为空列表。"""
    try:
        return await asyncio.wait_for(
            _search_impl(query, limit or MEMORY_TOP_K,
                         MEMORY_MIN_SCORE if min_score is None else min_score),
            timeout=max(0.1, float(timeout)),
        )
    except asyncio.TimeoutError:
        log.warning("semantic memory search timeout query_len=%d", len(query or ""))
        return []
    except Exception as e:
        log.warning("semantic memory search failed: %r", e)
        return []
