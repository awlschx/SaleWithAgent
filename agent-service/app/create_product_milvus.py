# -*- coding: utf-8 -*-
"""全量重建商品向量库（Milvus Lite）。

用法（在 agent-service 目录下）：
    python -m app.create_product_milvus

卫生约束：
  1. 从 Java `GET /internal/products/all` 按 SliceResult 分页拉取，校验
     HTTP 状态 / `code == 200` / `data.items` / `hasMore` / `nextCursor`；按 id 去重；
     **0 条数据拒绝重建**（防止上游异常时把现役向量库清空）。
  2. 向量文本 = `name + category + spec`（Java 现在返回 `spec` 字符串；兼容旧的 `specs` 列表）。
  3. 全部商品向量化成功并校验条数/维度（1024）之后才写库；失败不动现役集合。
  4. 先写暂存集合 `products__staging` 并校验 row_count，再原子换名：
     `products` → `products__backup`，`products__staging` → `products`，最后删备份；
     中途失败清理暂存并回滚备份。若上次中断留下「products 不存在、products__backup 存在」，
     启动时自动恢复备份。
  5. 全部用 `log` 记录，不再 print 商品/向量。
"""
import asyncio
import math
import os
from time import monotonic
from typing import Any

import httpx
from dotenv import load_dotenv
from langchain_openai import OpenAIEmbeddings
from pydantic import SecretStr

from app.http_client import close_client, get_client
from app.logging import log
from app.milvus import close_milvus, get_milvus

load_dotenv(override=True)

COLLECTION = "products"
STAGING_COLLECTION = "products__staging"
BACKUP_COLLECTION = "products__backup"
EMBED_DIM = 1024
PAGE_SIZE = 500
EMBED_BATCH = 64
UPSERT_BATCH = 500

EMBED_TIMEOUT_S = float(os.environ.get("EMBED_TIMEOUT_S", "10"))
EMBED_MAX_RETRIES = int(os.environ.get("EMBED_MAX_RETRIES", "1"))

embed = OpenAIEmbeddings(
    model="text-embedding-v4",
    api_key=SecretStr(os.environ["DASHSCOPE_API_KEY"]),
    base_url="https://dashscope.aliyuncs.com/compatible-mode/v1",
    chunk_size=10,
    check_embedding_ctx_length=False,
    dimensions=EMBED_DIM,
    timeout=EMBED_TIMEOUT_S,
    max_retries=EMBED_MAX_RETRIES,
)


class BuildError(RuntimeError):
    """可预期的建库失败（上游契约 / 数据校验 / 向量化 / 写入校验）。"""


def _spec_text(spec: Any) -> str:
    if spec is None:
        return ""
    if isinstance(spec, str):
        return " ".join(spec.split())
    if isinstance(spec, (list, tuple)):
        return " ".join(str(x).strip() for x in spec if x is not None and str(x).strip())
    return str(spec).strip()


def product_text(product: dict) -> str:
    parts = [product.get("name", ""), product.get("category", ""), product.get("spec_text", "")]
    return " ".join(p for p in (str(x).strip() for x in parts) if p)


def _parse_page(payload: Any) -> tuple[list[dict], bool, int | None]:
    """校验 Java Result{code,message,data:{items,hasMore,nextCursor}} 并取出分页信息。"""
    if not isinstance(payload, dict):
        raise BuildError(f"响应体不是 JSON 对象: {type(payload).__name__}")
    code = payload.get("code")
    if code != 200:
        raise BuildError(f"Java 返回 code={code!r} message={payload.get('message')!r}")
    data = payload.get("data")
    if not isinstance(data, dict):
        raise BuildError(f"响应 data 不是对象: {type(data).__name__}")
    items = data.get("items")
    if not isinstance(items, list):
        raise BuildError(f"data.items 不是列表: {type(items).__name__}")
    has_more = data.get("hasMore")
    if not isinstance(has_more, bool):
        raise BuildError(f"data.hasMore 必须是布尔值: {has_more!r}")
    next_cursor = data.get("nextCursor")
    if next_cursor is not None and not isinstance(next_cursor, int):
        raise BuildError(f"data.nextCursor 必须是整数或 null: {next_cursor!r}")
    if has_more and next_cursor is None:
        raise BuildError("data.hasMore=true 但 nextCursor=null")
    if not items and has_more:
        raise BuildError("data.items 为空但 hasMore=true")
    return items, has_more, next_cursor


def _validate_product(item: Any, page: int) -> dict:
    if not isinstance(item, dict):
        raise BuildError(f"第 {page} 页商品条目不是对象: {str(item)[:120]}")
    pid = item.get("id")
    if not isinstance(pid, int) or isinstance(pid, bool) or pid <= 0:
        raise BuildError(f"第 {page} 页商品 id 非法: {pid!r}")
    name = item.get("name")
    category = item.get("category")
    if not isinstance(name, str) or not name.strip():
        raise BuildError(f"商品 id={pid} 缺少 name")
    if not isinstance(category, str) or not category.strip():
        raise BuildError(f"商品 id={pid} 缺少 category")
    try:
        price = float(item.get("price"))
    except (TypeError, ValueError):
        raise BuildError(f"商品 id={pid} price 非法: {item.get('price')!r}") from None
    if price < 0:
        raise BuildError(f"商品 id={pid} price 为负: {price}")
    spec = item.get("spec")
    if spec is None:
        spec = item.get("specs")      # 兼容旧 Java 返回 specs 列表的形态
    return {
        "id": pid,
        "name": name.strip(),
        "category": category.strip(),
        "price": price,
        "spec_text": _spec_text(spec),
    }


async def fetch_all_products(
    http: httpx.AsyncClient,
    base_url: str,
    token: str,
    *,
    page_size: int = PAGE_SIZE,
) -> list[dict]:
    """分页拉取全部商品并完成校验；任何契约异常都抛 BuildError（调用方不会动现役集合）。"""
    if page_size <= 0:
        raise ValueError("page_size 必须为正整数")
    products: dict[int, dict] = {}
    cursor = 0
    page = 0
    while True:
        page += 1
        try:
            response = await http.get(
                url=base_url.rstrip("/") + "/internal/products/all",
                params={"limit": page_size, "currentProductId": cursor},
                headers={"X-Internal-Token": token, "X-User-Id": "0"},
            )
        except httpx.HTTPError as e:
            raise BuildError(f"拉取第 {page} 页失败（传输异常）: {e!r}") from e
        if response.status_code != 200:
            raise BuildError(f"拉取第 {page} 页失败 HTTP {response.status_code}: {response.text[:200]!r}")
        try:
            payload = response.json()
        except Exception as e:
            raise BuildError(f"拉取第 {page} 页返回非 JSON: {e!r}") from e
        items, has_more, next_cursor = _parse_page(payload)
        for raw in items:
            product = _validate_product(raw, page)
            if product["id"] in products:
                raise BuildError(f"分页返回重复商品 id={product['id']}（第 {page} 页）")
            products[product["id"]] = product
        log.info(
            "fetch products page=%d items=%d total=%d hasMore=%s nextCursor=%s",
            page, len(items), len(products), has_more, next_cursor,
        )
        if not has_more:
            break
        if next_cursor is None or next_cursor <= cursor:
            raise BuildError(f"分页游标未前进: cursor={cursor} nextCursor={next_cursor}")
        cursor = next_cursor
    if not products:
        raise BuildError("上游返回 0 条商品，拒绝重建（不清空现役向量库）")
    return sorted(products.values(), key=lambda x: x["id"])


async def build_rows(
    products: list[dict],
    embed_model,
    *,
    batch_size: int = EMBED_BATCH,
) -> list[dict]:
    """分批向量化并校验条数/维度；任何失败抛 BuildError（调用方不会动现役集合）。"""
    if not products:
        raise BuildError("拒绝用空商品列表构建向量")
    if batch_size <= 0:
        raise ValueError("batch_size 必须为正整数")
    rows: list[dict] = []
    total = len(products)
    for start in range(0, total, batch_size):
        batch = products[start:start + batch_size]
        texts = [product_text(p) for p in batch]
        try:
            vectors = await embed_model.aembed_documents(texts)
        except Exception as e:
            raise BuildError(
                f"向量化失败（第 {start // batch_size + 1} 批，{len(batch)} 条）: {e!r}"
            ) from e
        if not isinstance(vectors, (list, tuple)) or len(vectors) != len(batch):
            got = len(vectors) if isinstance(vectors, (list, tuple)) else type(vectors).__name__
            raise BuildError(f"向量数量不匹配: expected={len(batch)} got={got}")
        for product, vec in zip(batch, vectors):
            if not isinstance(vec, (list, tuple)) or len(vec) != EMBED_DIM:
                got = len(vec) if isinstance(vec, (list, tuple)) else type(vec).__name__
                raise BuildError(f"商品 id={product['id']} 向量维度异常: expected={EMBED_DIM} got={got}")
            try:
                vector = [float(x) for x in vec]
            except (TypeError, ValueError) as e:
                raise BuildError(f"商品 id={product['id']} 向量含非数值: {e!r}") from e
            if not all(math.isfinite(x) for x in vector):
                raise BuildError(f"商品 id={product['id']} 向量含 NaN/Inf")
            rows.append({
                "id": product["id"],
                "vector": vector,
                "price": product["price"],
                "category": product["category"],
            })
        log.info("embed products batch=%d/%d done=%d/%d",
                 start // batch_size + 1, (total + batch_size - 1) // batch_size,
                 min(start + batch_size, total), total)
    return rows


def _row_count(stats: Any) -> int:
    try:
        return int((stats or {}).get("row_count", 0))
    except (TypeError, ValueError, AttributeError):
        raise BuildError(f"无法解析集合 row_count: {stats!r}") from None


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
    collection: str = COLLECTION,
    staging: str = STAGING_COLLECTION,
    backup: str = BACKUP_COLLECTION,
    dimension: int = EMBED_DIM,
    upsert_batch: int = UPSERT_BATCH,
) -> None:
    """写暂存集合 → 校验 → 换名切换；失败清理暂存并尽量回滚，现役集合不丢。"""
    if not rows:
        raise BuildError("拒绝用空数据重建集合")
    if upsert_batch <= 0:
        raise ValueError("upsert_batch 必须为正整数")

    # 上次中断恢复：products 不在但 backup 在 → 先恢复，再走正常重建
    if not client.has_collection(collection) and client.has_collection(backup):
        log.warning("检测到上次中断遗留备份 %s，恢复为 %s", backup, collection)
        client.rename_collection(backup, collection)

    if client.has_collection(staging):
        log.warning("清理遗留暂存集合 %s", staging)
        client.drop_collection(staging)

    try:
        client.create_collection(staging, dimension=dimension, metric_type="COSINE")
        for start in range(0, len(rows), upsert_batch):
            batch = rows[start:start + upsert_batch]
            client.upsert(staging, batch)
            log.info("upsert staging %d/%d", min(start + len(batch), len(rows)), len(rows))
        count = _row_count(client.get_collection_stats(staging))
        if count != len(rows):
            raise BuildError(f"暂存集合 row_count 校验失败: expected={len(rows)} got={count}")
    except Exception:
        _safe_drop(client, staging)
        raise

    if client.has_collection(collection):
        # products 与 backup 并存只可能是上次删备份失败，product 是现役，清掉旧备份
        if client.has_collection(backup):
            log.warning("清理遗留备份集合 %s", backup)
            client.drop_collection(backup)
        client.rename_collection(collection, backup)
        try:
            client.rename_collection(staging, collection)
        except Exception:
            log.error("切换集合失败，尝试回滚 %s -> %s", backup, collection)
            try:
                if client.has_collection(backup) and not client.has_collection(collection):
                    client.rename_collection(backup, collection)
            except Exception as rollback_err:
                log.error("回滚失败，请人工恢复备份集合 %s: %r", backup, rollback_err)
            _safe_drop(client, staging)
            raise
        try:
            client.drop_collection(backup)
        except Exception as e:
            log.warning("删除旧备份 %s 失败（不影响新集合，下次重建会清理）: %r", backup, e)
    else:
        try:
            client.rename_collection(staging, collection)
        except Exception:
            _safe_drop(client, staging)
            raise

    final_count = _row_count(client.get_collection_stats(collection))
    log.info("集合切换完成 collection=%s rows=%d", collection, final_count)


async def main() -> int:
    base_url = os.environ.get("JAVA_BASE_URL")
    token = os.environ.get("INTERNAL_TOKEN")
    if not base_url or not token:
        log.error("缺少环境变量 JAVA_BASE_URL / INTERNAL_TOKEN，无法拉取商品")
        return 2
    started = monotonic()
    try:
        client = get_milvus()
        http = get_client()
        products = await fetch_all_products(http, base_url, token, page_size=PAGE_SIZE)
        log.info("商品拉取完成 total=%d elapsed=%.1fs", len(products), monotonic() - started)
        rows = await build_rows(products, embed)
        rebuild_collection(client, rows)
        log.info("向量库重建完成 total=%d elapsed=%.1fs", len(rows), monotonic() - started)
        return 0
    except BuildError as e:
        log.error("建库失败: %s", e)
        return 1
    except Exception as e:
        log.exception("建库异常: %r", e)
        return 1
    finally:
        try:
            await close_client()
        except Exception as e:
            log.warning("关闭 http client 失败: %r", e)
        try:
            await asyncio.to_thread(close_milvus)
        except Exception as e:
            log.warning("关闭 milvus client 失败: %r", e)


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))
