# -*- coding: utf-8 -*-
"""临时探针：用 Milvus 里的真实商品向量当查询向量，验证阶梯行为（不依赖 embedding API）。

    python scripts/_probe_ladder.py

四个场景：
  1. 类目正确         → L0 命中，不降级
  2. 类目错但库里有货 → L0 返回 20 条无关商品，**不降级**（N2 的盲区：零命中触发抓不到错映射）
  3. 类目值不存在     → L0 真零命中 → L1 去掉类目后命中（阶梯生效）
  4. 价格不可能       → 四级全空，证明价格条件任何一档都不放宽
"""
import asyncio
import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from dotenv import load_dotenv

load_dotenv(ROOT / ".env")

# 探针不调用 embedding（直接喂已有商品向量），但 app.tools 在 import 时就要这个 key
os.environ.setdefault("DASHSCOPE_API_KEY", "probe-dummy-never-used")

from app.milvus import get_milvus  # noqa: E402
from app.search_ladder import build_ladder, reset_stats, stats_text  # noqa: E402
from app.tools import _run_ladder  # noqa: E402


def sample_product():
    client = get_milvus()
    for expr in ("", "id >= 0"):
        try:
            rows = client.query(
                collection_name="products", filter=expr, limit=1,
                output_fields=["id", "category", "price", "vector"],
            )
            if rows:
                return rows[0]
        except Exception as e:          # 不同版本对空 expr 的容忍度不同，试下一个
            print(f"query filter={expr!r} failed: {e!r}")
    raise SystemExit("取不到样本商品，检查 data/milvus.db 是否已建库")


async def run(label, vec, **slots):
    keeps, used = await _run_ladder(vec, build_ladder(**slots))
    ids = [h["id"] for h in keeps]
    top1 = round(float(keeps[0]["distance"]), 3) if keeps else None
    print(f"{label:26s} level=L{used.level}({used.name:15s}) kept={len(keeps):2d} top1={top1} ids={ids[:3]}")
    return used.level, ids, top1


async def main():
    p = sample_product()
    vec = list(p["vector"])
    print(f"样本商品 id={p['id']} category={p['category']!r} price={p['price']} 维度={len(vec)}")
    wrong_cat = "服饰" if p["category"] != "服饰" else "数码"

    reset_stats()
    lv_ok, ids_ok, s0 = await run("1) 类目正确", vec, category=p["category"])
    lv_mis, ids_mis, s_mis = await run("2) 类目错(库里有货)", vec, category=wrong_cat)
    lv_miss, ids_miss, s_miss = await run("3) 类目值不存在", vec, category="电子")
    lv_price, ids_price, _ = await run("4) 价格不可能(<=1)", vec, price_max=1)

    print("-" * 60)
    print(stats_text())
    print(f"错类目 top1={s_mis}（样本 id={p['id']} 是否出现：{p['id'] in ids_mis}）")

    assert lv_ok == 0 and p["id"] in ids_ok, f"类目正确应命中 L0，实际 L{lv_ok} ids={ids_ok}"
    assert lv_mis == 0 and p["id"] not in ids_mis, "错类目预期不触发降级（零命中触发抓不到），行为与预期不符"
    assert lv_miss == 1 and p["id"] in ids_miss, f"真零命中应在 L1 降级命中，实际 L{lv_miss} ids={ids_miss}"
    assert ids_price == [], f"价格条件永不放宽，期望空结果，实际 {ids_price}"
    print("探针通过：L1 在真零命中时生效、价格约束未被放宽、错类目盲区已确认")


if __name__ == "__main__":
    asyncio.run(main())
