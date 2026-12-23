# -*- coding: utf-8 -*-
"""全量重建售后政策向量索引（Milvus Lite，独立集合 policies）。

用法（在 agent-service 目录下）：
    python -m app.create_policy_milvus

卫生约束（与商品建库同口径）：
  1. 规则文件来自 app/after_sale_rules.py::get_policy()（schema 校验、版本号/生效时间）；
  2. 一条 rule 一个 chunk，连同默认兜底条款；向量文本由规则标题/判断口径/条款/引导渲染；
  3. 全部条款向量化成功并校验条数/维度(1024)/NaN/Inf 之后才写库；空数据拒绝重建；
  4. 先写 policies__staging，校验 row_count，再原子换名切换：policies → policies__backup → policies__staging 切换为 policies；
     失败清理暂存并回滚备份；支持中断残留备份恢复；
  5. 向量索引版本与 policy_version 绑定：写入每条记录的 policy_version，检索按当前 policy_version 过滤。
"""
from __future__ import annotations

import asyncio
from time import monotonic
from typing import Any

from dotenv import load_dotenv
from pymilvus import DataType, MilvusClient

from app.after_sale_rules import PolicyConfigError, get_policy, policy_path
from app.embedding import create_embedding_model
from app.logging import log
from app.milvus import close_milvus, get_milvus
from app.policy_governance import write_index_receipt
from app.policy_rag import (
    POLICY_BACKUP_COLLECTION,
    POLICY_COLLECTION,
    POLICY_EMBED_DIM,
    POLICY_STAGING_COLLECTION,
    PolicyIndexError,
    build_policy_rows,
)

load_dotenv(override=True)

INSERT_BATCH = 64


def _make_schema():
    schema = MilvusClient.create_schema(auto_id=False, enable_dynamic_field=False)
    schema.add_field(field_name="id", datatype=DataType.INT64, is_primary=True)
    schema.add_field(field_name="vector", datatype=DataType.FLOAT_VECTOR, dim=POLICY_EMBED_DIM)
    schema.add_field(field_name="rule_id", datatype=DataType.VARCHAR, max_length=128)
    schema.add_field(field_name="policy_version", datatype=DataType.VARCHAR, max_length=64)
    schema.add_field(field_name="title", datatype=DataType.VARCHAR, max_length=512)
    schema.add_field(field_name="decision", datatype=DataType.VARCHAR, max_length=32)
    schema.add_field(field_name="reason_code", datatype=DataType.VARCHAR, max_length=64)
    schema.add_field(field_name="citation", datatype=DataType.VARCHAR, max_length=8192)
    schema.add_field(field_name="guidance", datatype=DataType.VARCHAR, max_length=4096)
    return schema


def _make_index_params(client: MilvusClient):
    index_params = client.prepare_index_params()
    index_params.add_index(field_name="vector", index_type="AUTOINDEX", metric_type="COSINE")
    return index_params


def _row_count(stats: Any) -> int:
    try:
        return int((stats or {}).get("row_count", 0))
    except (TypeError, ValueError, AttributeError):
        raise PolicyIndexError(f"无法解析集合 row_count: {stats!r}") from None


def _safe_drop(client, name: str) -> None:
    try:
        if client.has_collection(name):
            client.drop_collection(name)
    except Exception as e:
        log.warning("清理集合 %s 失败: %r", name, e)


def rebuild_collection(
    client,
    rows: list[dict],
    *,
    collection: str = POLICY_COLLECTION,
    staging: str = POLICY_STAGING_COLLECTION,
    backup: str = POLICY_BACKUP_COLLECTION,
    insert_batch: int = INSERT_BATCH,
) -> None:
    """写暂存集合 → 校验 → 换名切换；失败清理暂存并尽量回滚，现役索引不丢。"""
    if not rows:
        raise PolicyIndexError("拒绝用空数据重建政策索引")
    if insert_batch <= 0:
        raise ValueError("insert_batch 必须为正整数")

    # 上次中断恢复：policies 不在但 backup 在 → 先恢复
    if not client.has_collection(collection) and client.has_collection(backup):
        log.warning("检测到上次中断遗留备份 %s，恢复为 %s", backup, collection)
        client.rename_collection(backup, collection)

    if client.has_collection(staging):
        log.warning("清理遗留暂存集合 %s", staging)
        client.drop_collection(staging)

    try:
        client.create_collection(
            collection_name=staging,
            schema=_make_schema(),
            index_params=_make_index_params(client),
        )
        for start in range(0, len(rows), insert_batch):
            batch = rows[start:start + insert_batch]
            client.insert(collection_name=staging, data=batch)
            log.info("insert policy staging %d/%d", min(start + len(batch), len(rows)), len(rows))
        count = _row_count(client.get_collection_stats(staging))
        if count != len(rows):
            raise PolicyIndexError(f"政策暂存集合 row_count 校验失败: expected={len(rows)} got={count}")
    except Exception:
        _safe_drop(client, staging)
        raise

    if client.has_collection(collection):
        if client.has_collection(backup):
            log.warning("清理遗留备份集合 %s", backup)
            client.drop_collection(backup)
        client.rename_collection(collection, backup)
        try:
            client.rename_collection(staging, collection)
        except Exception:
            log.error("政策索引切换失败，尝试回滚 %s -> %s", backup, collection)
            try:
                if client.has_collection(backup) and not client.has_collection(collection):
                    client.rename_collection(backup, collection)
            except Exception as rollback_err:
                log.error("政策索引回滚失败，请人工恢复备份集合 %s: %r", backup, rollback_err)
            _safe_drop(client, staging)
            raise
        try:
            client.drop_collection(backup)
        except Exception as e:
            log.warning("删除政策旧备份 %s 失败（不影响新集合，下次重建会清理）: %r", backup, e)
    else:
        try:
            client.rename_collection(staging, collection)
        except Exception:
            _safe_drop(client, staging)
            raise

    final_count = _row_count(client.get_collection_stats(collection))
    # rename 后的集合在部分版本会处于 released 状态，显式 load 一次保证建库进程后续可检索
    try:
        client.load_collection(collection)
    except Exception as e:
        log.warning("加载政策集合 %s 失败（服务启动时 get_milvus 会再次 load）: %r", collection, e)
    log.info("政策集合切换完成 collection=%s rows=%d", collection, final_count)


async def main() -> int:
    started = monotonic()
    try:
        policy = get_policy()
        embed = create_embedding_model()
        rows = await build_policy_rows(policy, embed)
        client = get_milvus()
        await asyncio.to_thread(rebuild_collection, client, rows)
        # 写重建回执：绑定 policy_version + 政策文件 SHA-256 + 条款行数，发布门禁据此判断 RAG 已重建
        receipt = write_index_receipt(
            policy, policy_path(), rows=len(rows), collection=POLICY_COLLECTION,
        )
        log.info("政策索引重建完成 policy_version=%s clauses=%d path=%s receipt=%s elapsed=%.1fs",
                 policy.policy_version, len(rows), policy_path(),
                 receipt.get("policy_version"), monotonic() - started)
        return 0
    except (PolicyConfigError, PolicyIndexError) as e:
        log.error("政策索引建库失败: %s", e)
        return 1
    except Exception as e:
        log.exception("政策索引建库异常: %r", e)
        return 1
    finally:
        try:
            await asyncio.to_thread(close_milvus)
        except Exception as e:
            log.warning("关闭 milvus client 失败: %r", e)


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))
