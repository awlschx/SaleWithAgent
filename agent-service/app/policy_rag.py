# -*- coding: utf-8 -*-
"""售后政策 RAG：条款文档渲染、政策向量集合检索与索引常量。

定位：
- **只做解释/检索**：向量检索用于「政策咨询」与条款引用，不参与资格判定；
  资格判定由 Java 规则元数据引擎（precheck 返回）权威给出；Python 结构化规则仅作 RAG/回归/兼容兜底；
- 独立集合 `policies`（与商品 `products` 分开），按 `policy_version` 过滤，避免旧版本条款混入；
- 条款按 rule_id 切块（一条规则一块），元数据带 rule_id/title/decision/citation/guidance。
"""
from __future__ import annotations

import math
import os
from typing import Any

from app.after_sale_rules import PolicyDocument
from app.logging import log
from app.milvus import get_milvus

POLICY_COLLECTION = "policies"
POLICY_STAGING_COLLECTION = "policies__staging"
POLICY_BACKUP_COLLECTION = "policies__backup"
POLICY_EMBED_DIM = 1024
DEFAULT_TOP_K = int(os.environ.get("POLICY_RAG_TOP_K", "3"))
DEFAULT_MIN_SCORE = float(os.environ.get("POLICY_RAG_MIN_SCORE", "0.0"))

POLICY_OUTPUT_FIELDS = [
    "rule_id", "policy_version", "title", "decision", "reason_code", "citation", "guidance",
]
DEFAULT_RULE_ID = "DEFAULT"


class PolicyIndexError(RuntimeError):
    """政策向量索引不可用（未建库、版本不匹配后无结果）或检索异常。"""


def clause_documents(policy: PolicyDocument) -> list[dict]:
    """把政策规则（+默认兜底条款）渲染成可检索条款；一条规则一个 chunk。"""
    docs: list[dict] = []
    for rule in policy.rules:
        if not rule.enabled:
            continue
        search_text = "\n".join(
            part for part in (
                f"售后政策条款 {rule.id}：{rule.title}",
                f"判断口径：{rule.message}",
                f"条款原文：{rule.citation}",
                f"办理引导：{rule.guidance}" if rule.guidance else "",
            ) if part
        )
        docs.append({
            "rule_id": rule.id,
            "title": rule.title,
            "decision": rule.decision,
            "reason_code": rule.reason_code,
            "citation": rule.citation,
            "guidance": rule.guidance,
            "search_text": search_text,
        })

    d = policy.defaults
    default_text = "\n".join(
        part for part in (
            f"售后政策兜底条款 {DEFAULT_RULE_ID}：未命中具体规则时的处理",
            f"判断口径：{d.message}",
            f"条款原文：{d.citation}" if d.citation else "",
            f"办理引导：{d.guidance}" if d.guidance else "",
        ) if part
    )
    docs.append({
        "rule_id": DEFAULT_RULE_ID,
        "title": "默认规则（未命中具体条款）",
        "decision": d.decision,
        "reason_code": d.reason_code,
        "citation": d.citation,
        "guidance": d.guidance,
        "search_text": default_text,
    })
    return docs


def _validate_vector(vec: Any, idx: int, embed_dim: int) -> list[float]:
    if not isinstance(vec, (list, tuple)) or len(vec) != embed_dim:
        raise PolicyIndexError(
            f"第 {idx} 条政策条款向量维度不合法：期望 {embed_dim}，实际 {len(vec) if isinstance(vec, (list, tuple)) else type(vec).__name__}"
        )
    out: list[float] = []
    for x in vec:
        if isinstance(x, bool) or not isinstance(x, (int, float)):
            raise PolicyIndexError(f"第 {idx} 条政策条款向量含非数字值")
        xf = float(x)
        if not math.isfinite(xf):
            raise PolicyIndexError(f"第 {idx} 条政策条款向量含 NaN/Inf")
        out.append(xf)
    return out


async def build_policy_rows(policy: PolicyDocument, embed_model, *,
                            embed_dim: int = POLICY_EMBED_DIM) -> list[dict]:
    """生成待写入 `policies` 集合的行（id/vector/元数据）。"""
    docs = clause_documents(policy)
    if not docs:
        raise PolicyIndexError("政策文件没有可索引的条款")
    texts = [d["search_text"] for d in docs]
    try:
        vectors = await embed_model.aembed_documents(texts)
    except Exception as e:
        raise PolicyIndexError(f"政策条款向量化失败: {e!r}") from e
    if not isinstance(vectors, list) or len(vectors) != len(docs):
        raise PolicyIndexError(
            f"政策条款向量数量不匹配：期望 {len(docs)}，实际 {len(vectors) if isinstance(vectors, list) else type(vectors).__name__}"
        )
    rows: list[dict] = []
    for i, (doc, vec) in enumerate(zip(docs, vectors), start=1):
        vector = _validate_vector(vec, i, embed_dim)
        rows.append({
            "id": i,
            "vector": vector,
            "rule_id": doc["rule_id"],
            "policy_version": policy.policy_version,
            "title": doc["title"][:200],
            "decision": doc["decision"],
            "reason_code": doc["reason_code"][:64],
            "citation": doc["citation"][:2000],
            "guidance": doc["guidance"][:1000],
        })
    return rows


def _escape_filter_value(value: str) -> str:
    return value.replace("\\", "\\\\").replace('"', '\\"')


def _obj_get(obj: Any, key: str, default=None):
    if isinstance(obj, dict):
        return obj.get(key, default)
    return getattr(obj, key, default)


def policy_index_status(policy_version: str, *, client=None) -> dict:
    """检查 policies 集合是否存在/已加载/是否包含当前 policy_version（供启动健康检查与运维脚本）。

    不抛异常（返回 available=False + reason），避免启动预热因向量库暂不可用阻断主链路。
    """
    try:
        client = client or get_milvus()
        if not client.has_collection(POLICY_COLLECTION):
            return {"available": False, "policy_version": policy_version, "rows": 0,
                    "reason": "policies collection not built"}
        try:
            client.load_collection(POLICY_COLLECTION)
        except Exception:
            pass
        filt = f'policy_version == "{_escape_filter_value(policy_version)}"'
        try:
            rows = client.query(collection_name=POLICY_COLLECTION, filter=filt,
                                output_fields=["rule_id"], limit=1)
        except Exception as e:
            rows = []
            err = f"{type(e).__name__}: {e}"
        else:
            err = None
        try:
            stats = client.get_collection_stats(POLICY_COLLECTION) or {}
            total = int(stats.get("row_count", 0))
        except Exception:
            total = 0
        if rows:
            return {"available": True, "policy_version": policy_version, "rows": total, "reason": None}
        return {"available": False, "policy_version": policy_version, "rows": total,
                "reason": err or "current policy_version not found in policies collection"}
    except Exception as e:
        return {"available": False, "policy_version": policy_version, "rows": 0,
                "reason": f"{type(e).__name__}: {e}"}


def verify_policy_index(policy: PolicyDocument, *, client=None) -> dict:
    """发布前强校验：policies 集合中存在当前 policy_version 的完整条款集合（rule_id + 行数）。"""
    expected_ids = [doc["rule_id"] for doc in clause_documents(policy)]
    out: dict = {
        "ok": False,
        "policy_version": policy.policy_version,
        "expected_rows": len(expected_ids),
        "actual_rows": 0,
        "missing_rule_ids": [],
        "duplicate_rule_ids": [],
        "reason": None,
    }
    try:
        client = client or get_milvus()
        if not client.has_collection(POLICY_COLLECTION):
            out["reason"] = "policies collection not built"
            return out
        try:
            client.load_collection(POLICY_COLLECTION)
        except Exception:
            pass
        filt = f'policy_version == "{_escape_filter_value(policy.policy_version)}"'
        rows = client.query(
            collection_name=POLICY_COLLECTION,
            filter=filt,
            output_fields=["rule_id", "policy_version"],
            limit=max(100, len(expected_ids) + 10),
        ) or []
        actual_ids: list[str] = []
        for row in rows:
            rid = str(_obj_get(row, "rule_id", "") or "")
            if rid:
                actual_ids.append(rid)
        expected_set = set(expected_ids)
        missing = sorted(expected_set - set(actual_ids))
        seen: set[str] = set()
        duplicates: set[str] = set()
        for rid in actual_ids:
            if rid in seen:
                duplicates.add(rid)
            seen.add(rid)
        out.update({
            "actual_rows": len(actual_ids),
            "missing_rule_ids": missing,
            "duplicate_rule_ids": sorted(duplicates),
        })
        if missing:
            out["reason"] = f"missing rule_ids: {missing}"
        elif duplicates:
            out["reason"] = f"duplicate rule_ids: {sorted(duplicates)}"
        elif len(actual_ids) != len(expected_ids):
            out["reason"] = f"row count mismatch: expected={len(expected_ids)} actual={len(actual_ids)}"
        else:
            out["ok"] = True
        return out
    except Exception as e:
        out["reason"] = f"{type(e).__name__}: {e}"
        return out


def search_policy_clauses(query_emb: list[float], policy_version: str, *,
                          limit: int = DEFAULT_TOP_K,
                          min_score: float = DEFAULT_MIN_SCORE,
                          client=None) -> list[dict]:
    """同步检索政策条款；仅允许在线程池里调用（Milvus 同步阻塞）。"""
    if not isinstance(query_emb, (list, tuple)) or not query_emb:
        raise PolicyIndexError("查询向量为空")
    client = client or get_milvus()
    try:
        if not client.has_collection(POLICY_COLLECTION):
            raise PolicyIndexError("政策向量索引尚未建立（policies 集合不存在）")
        filt = f'policy_version == "{_escape_filter_value(policy_version)}"'
        hits = client.search(
            collection_name=POLICY_COLLECTION,
            data=[list(query_emb)],
            filter=filt,
            limit=max(1, int(limit)),
            search_params={"metric_type": "COSINE", "params": {"ef": 128}},
            output_fields=POLICY_OUTPUT_FIELDS,
            timeout=3.0,
        )
    except PolicyIndexError:
        raise
    except Exception as e:
        raise PolicyIndexError(f"政策向量检索失败: {e!r}") from e

    rows = hits[0] if hits else []
    out: list[dict] = []
    for h in rows or []:
        distance = _obj_get(h, "distance", 0.0)
        try:
            score = float(distance)
        except (TypeError, ValueError):
            score = 0.0
        if score < float(min_score):
            continue
        entity = _obj_get(h, "entity", None)
        if not isinstance(entity, dict):
            entity = h
        out.append({
            "rule_id": str(_obj_get(entity, "rule_id", "") or ""),
            "policy_version": str(_obj_get(entity, "policy_version", "") or ""),
            "title": str(_obj_get(entity, "title", "") or ""),
            "decision": str(_obj_get(entity, "decision", "") or ""),
            "reason_code": str(_obj_get(entity, "reason_code", "") or ""),
            "citation": str(_obj_get(entity, "citation", "") or ""),
            "guidance": str(_obj_get(entity, "guidance", "") or ""),
            "score": round(score, 4),
        })
    return out


__all__ = [
    "DEFAULT_MIN_SCORE",
    "DEFAULT_RULE_ID",
    "DEFAULT_TOP_K",
    "POLICY_BACKUP_COLLECTION",
    "POLICY_COLLECTION",
    "POLICY_EMBED_DIM",
    "POLICY_STAGING_COLLECTION",
    "PolicyIndexError",
    "build_policy_rows",
    "clause_documents",
    "policy_index_status",
    "search_policy_clauses",
    "verify_policy_index",
]
