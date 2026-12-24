# -*- coding: utf-8 -*-
"""test1.py —— 抽象 query 的检索对照实验（A/B）。

A 组：原句直接 embed → Milvus → top-k（不做任何改写）
B 组：qwen 把原句改写成 1–3 个具体商品词 → 每路各自 embed+检索 → 按相似度合并去重 → top-k

两者都走线上同一档：`CATEGORY` 不传、阈值 0.30、limit 50（即 N2 阶梯的 L0），
差别只在"查询文本"和"检索路数"，不掺 category/价格，避免把槽位和改写混在一起。

跑法：
    python scripts/test1.py                # 跑实验，写 scripts/test1_result.csv
    python scripts/test1.py --selftest     # 不联网：只验合并/打分逻辑
    python scripts/test1.py --score        # 读 CSV 里手工填的 A_hit/B_hit，算命中率

前置：
    1. `.env` 里有 DASHSCOPE_API_KEY（**当前缺**，必须先补，否则跑不了）
    2. uvicorn 停掉（Milvus Lite 单进程文件锁）
    3. Java 不用起 —— 本实验只打到 Milvus，不回表、不走 Java

判读：
    脚本只给客观信号（top1 相似度、重叠数、空结果率）。
    "是否相关"要人看 CSV 的 A_relevant / B_relevant 打 1/0，再 `--score` 算命中率：
      A 明显不差于 B  → 改写可以砍，省一次 LLM、少一类枚举
      B 明显更好       → 改写保留，且下一步把 queries 做成工具 schema 的数组参数
"""
import argparse
import asyncio
import csv
import json
import os
import re
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")

OUT = ROOT / "scripts" / "test1_result.csv"
CATALOG = ROOT / "scripts" / "_catalog.json"
THRESHOLD = 0.30        # 与线上 L0 一致
SEARCH_LIMIT = 50       # 与线上 L0 一致
MAX_ROUTES = 3


def catalog_names() -> dict[int, str]:
    """商品名从目录文件取。Milvus 集合只存了 id/vector/price/category，
    name 在建库时只拼进了 embedding 文本，没入库（create_product_milvus.py:59）。"""
    try:
        data = json.loads(CATALOG.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return {}
    rows = data if isinstance(data, list) else (data.get("data") or data.get("items") or [])
    names = {}
    for r in rows:
        try:
            names[int(r["id"])] = str(r.get("name") or "")
        except (KeyError, TypeError, ValueError):
            continue
    return names

# 抽象需求：没有直接品类词，靠语义/常识映射
QUERIES = [
    "我想买一些比较能彰显我的气质的商品",
    "有没有显年轻的护肤品",
    "送丈母娘的中秋礼物",
    "办公室犯困提神喝什么",
    "学生党宿舍里好用的小东西",
    "想给爸妈买点实用的",
    "有没有适合夏天户外暴晒用的",
    "家里想添点有氛围感的东西",
    "有没有看起来就很贵的摆件",
    "通勤路上能打发时间的小玩意",
    "想送男朋友一个不会出错的礼物",
    "最近皮肤干，想找补水效果好的",
    "有没有适合男朋友生日送的",
    "想买点能让家里显得有品位的",
]

REWRITE_PROMPT = (
    "你是商品检索改写器。把用户的抽象需求改写成 1–3 个"
    "“能在商品标题里直接对上”的中文商品词（品类名或物件名），"
    "例如“有气质”→“围巾”“香水”“香薰”。"
    "禁止写品牌、价格、形容词、完整句子。"
    '只输出 JSON 数组，不要解释，例如 ["围巾","香水","香薰"]。'
)


def merge(candidates: list[dict], k: int) -> list[dict]:
    """多路候选按 id 去重（保留最高相似度），再按相似度降序取前 k。"""
    best: dict[int, dict] = {}
    for h in candidates:
        pid = int(h["id"])
        if pid not in best or float(h["distance"]) > float(best[pid]["distance"]):
            best[pid] = {"id": pid, "distance": float(h["distance"])}
    return sorted(best.values(), key=lambda x: -x["distance"])[:k]


SKU_SUFFIX_RE = re.compile(r"\s*\d{3,4}$")


def base_name(name: str) -> str:
    """把 SKU 名压回款式名：'工装直筒裤 复古水洗 0278' → '工装直筒裤 复古水洗'。
    库是 2016 SKU / 36 款式（平均一款 56 个 SKU），不折叠的话 top5 是同一款的 5 个 SKU。"""
    return SKU_SUFFIX_RE.sub("", (name or "").strip()).strip()


def top_styles(candidates: list[dict], names: dict[int, str], k: int) -> list[dict]:
    """按款式去重后取前 k 个不同款式（保留该款式里相似度最高的 SKU）。"""
    out, seen = [], set()
    for h in sorted(candidates, key=lambda x: -x["distance"]):
        style = base_name(names.get(h["id"], "")) or f"id:{h['id']}"
        if style in seen:
            continue
        seen.add(style)
        out.append(h)
        if len(out) >= k:
            break
    return out


def parse_routes(text: str) -> list[str]:
    """从模型输出里抠出查询词数组；抠不到就按分隔符兜底。"""
    if not isinstance(text, str):
        text = str(text)
    raw = None
    m = re.search(r"\[[\s\S]*?\]", text)
    if m:
        try:
            raw = json.loads(m.group(0))
        except json.JSONDecodeError:
            raw = None
    if raw is None:                       # 兜底：只有出现分隔符才切，避免把整句散文当成查询词
        stripped = text.strip().strip("[]")
        raw = re.split(r"[，,、\n]", stripped) if re.search(r"[，,、\n]", stripped) else []
    routes, seen = [], set()
    for item in raw:
        route = str(item).strip().strip('"\'“”').strip()
        if not route or route in seen or len(route) > 12:
            continue
        seen.add(route)
        routes.append(route)
    return routes[:MAX_ROUTES]


async def _rewrite(llm, query: str) -> list[str]:
    msg = await llm.ainvoke([("system", REWRITE_PROMPT), ("user", query)])
    content = msg.content if isinstance(msg.content, str) else str(msg.content)
    return parse_routes(content)


async def run(k: int) -> None:
    # 先查 key 再导模块：app.tools 在 import 阶段就要 DASHSCOPE_API_KEY
    if not os.environ.get("DASHSCOPE_API_KEY"):
        sys.exit("缺少 DASHSCOPE_API_KEY：改 .env 或设环境变量后再跑（--selftest 不需要）")

    # 网络/模型依赖放到函数内，--selftest 才能不导这些模块
    from app.llm import llm
    from app.milvus import close_milvus
    from app.search_ladder import select
    from app.tools import _milvus_search, embed_model

    names = catalog_names()

    def names_of(ids) -> dict[int, str]:
        return {int(i): names.get(int(i), "") for i in ids}

    async def search(text: str) -> list[dict]:
        """返回该查询过阈值后的全部候选（不截断），由调用方做款式折叠。"""
        emb = await embed_model.aembed_query(text)
        hits = await asyncio.to_thread(_milvus_search, emb, "", SEARCH_LIMIT)
        return merge([{"id": h["id"], "distance": h["distance"]} for h in select(hits, THRESHOLD)], SEARCH_LIMIT)

    rows = []
    for idx, q in enumerate(QUERIES, 1):
        try:
            t0 = time.perf_counter()
            a_cands = await search(q)
            a_top = top_styles(a_cands, names, k)
            t_a = time.perf_counter() - t0

            t0 = time.perf_counter()
            routes = await _rewrite(llm, q)
            b_pool = []
            for r in routes:
                b_pool.extend(await search(r))
            b_top = top_styles(b_pool, names, k)
            t_b = time.perf_counter() - t0

            name_map = names_of([h["id"] for h in a_top] + [h["id"] for h in b_top])
            a_ids = [h["id"] for h in a_top]
            b_ids = [h["id"] for h in b_top]
            overlap = len(set(a_ids) & set(b_ids))

            def fmt(top):
                return " / ".join(f"{h['id']} {name_map.get(h['id'], '?')[:14]} ({h['distance']:.3f})" for h in top)

            print(f"\n[{idx}] {q}")
            print(f"    A 原句   top1={a_top[0]['distance'] if a_top else 0:.3f} "
                  f"候选{len(a_cands)}→款式{len(a_top)}: {fmt(a_top) or '(空)'}")
            print(f"    B 改写   routes={routes} top1={b_top[0]['distance'] if b_top else 0:.3f} "
                  f"候选{len(b_pool)}→款式{len(b_top)}: {fmt(b_top) or '(空)'}")
            print(f"    重叠 {overlap}/{k}   A {t_a * 1000:.0f}ms  B(含改写) {t_b * 1000:.0f}ms")

            rows.append({
                "query": q,
                "A_top1": round(a_top[0]["distance"], 4) if a_top else "",
                "A_cands": len(a_cands),
                "A_top_ids": " ".join(str(i) for i in a_ids),
                "A_top_names": " / ".join(name_map.get(i, "") for i in a_ids),
                "B_routes": "|".join(routes),
                "B_top1": round(b_top[0]["distance"], 4) if b_top else "",
                "B_cands": len(b_pool),
                "B_top_ids": " ".join(str(i) for i in b_ids),
                "B_top_names": " / ".join(name_map.get(i, "") for i in b_ids),
                "overlap": overlap,
                "A_latency_ms": int(t_a * 1000),
                "B_latency_ms": int(t_b * 1000),
                "A_relevant": "",      # 人工填 1/0
                "B_relevant": "",      # 人工填 1/0
                "error": "",
            })
        except Exception as e:
            # 单条失败不中断整轮：14 条跑到第 9 条挂掉，前面 8 条的结论也还是有用的
            print(f"\n[{idx}] {q}\n    ! 失败：{e!r}")
            rows.append({
                "query": q, "A_top1": "", "A_cands": 0, "A_top_ids": "", "A_top_names": "",
                "B_routes": "", "B_top1": "", "B_cands": 0, "B_top_ids": "", "B_top_names": "",
                "overlap": 0, "A_latency_ms": 0, "B_latency_ms": 0,
                "A_relevant": "", "B_relevant": "", "error": repr(e),
            })

    with OUT.open("w", newline="", encoding="utf-8-sig") as f:
        w = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        w.writeheader()
        w.writerows(rows)

    ok = [r for r in rows if not r["error"]]
    n = len(ok)
    failed = len(rows) - n
    a_sims = [r["A_top1"] for r in ok if r["A_top1"] != ""]
    b_sims = [r["B_top1"] for r in ok if r["B_top1"] != ""]
    print("\n========== 客观信号 ==========")
    print(f"有效样本 {n} 条" + (f"（失败 {failed} 条，见 CSV error 列）" if failed else ""))
    if n and a_sims and b_sims:
        print(f"A 平均 top1={sum(a_sims) / len(a_sims):.3f}，B 平均 top1={sum(b_sims) / len(b_sims):.3f}")
        print(f"空结果：A {sum(1 for r in ok if not r['A_top_ids'])} 条，"
              f"B {sum(1 for r in ok if not r['B_top_ids'])} 条")
        print(f"平均重叠 {sum(r['overlap'] for r in ok) / n:.1f}/{k}")
        print(f"平均延迟：A {sum(r['A_latency_ms'] for r in ok) // n}ms，"
              f"B {sum(r['B_latency_ms'] for r in ok) // n}ms（含改写）")
    print(f"\nCSV 已写入 {OUT}")
    print("下一步：在 A_relevant / B_relevant 列填 1/0（看 top5 里有没有对题的），再跑 --score")
    await close_milvus()


def show() -> None:
    """把 CSV 渲染成可读对照（名字从目录补齐），不用开 Excel。"""
    if not OUT.exists():
        sys.exit(f"找不到 {OUT}，先跑一次 python scripts/test1.py")
    names = catalog_names()
    with OUT.open(encoding="utf-8-sig") as f:
        rows = list(csv.DictReader(f))

    def fmt(ids) -> str:
        parts = []
        for x in (ids or "").split():
            try:
                pid = int(x)
            except ValueError:
                continue
            parts.append(f"{pid} {names.get(pid, '?')[:18]}")
        return " / ".join(parts) or "(空)"

    for i, r in enumerate(rows, 1):
        print(f"\n[{i}] {r['query']}   重叠 {r['overlap']}")
        print(f"   A 原句 top1={r['A_top1']}: {fmt(r['A_top_ids'])}")
        print(f"   B 改写 top1={r['B_top1']} 路由={r['B_routes']}: {fmt(r['B_top_ids'])}")
        print(f"   标注：A_relevant={r['A_relevant'] or '?'}  B_relevant={r['B_relevant'] or '?'}")


def score() -> None:
    if not OUT.exists():
        sys.exit(f"找不到 {OUT}，先跑一次 python scripts/test1.py")
    with OUT.open(encoding="utf-8-sig") as f:
        rows = list(csv.DictReader(f))

    def label(row, key):
        v = (row.get(key) or "").strip()
        return int(v) if v in ("0", "1") else None

    marked = [(label(r, "A_relevant"), label(r, "B_relevant")) for r in rows]
    marked = [(a, b) for a, b in marked if a is not None and b is not None]
    if not marked:
        sys.exit("CSV 里还没有填 A_relevant / B_relevant（1=对题，0=不对），填完再跑")

    n = len(marked)
    a_hit = sum(a for a, _ in marked)
    b_hit = sum(b for _, b in marked)
    only_a = sum(1 for a, b in marked if a == 1 and b == 0)
    only_b = sum(1 for a, b in marked if a == 0 and b == 1)
    print(f"已标注 {n} 条")
    print(f"A（原句）命中 {a_hit}/{n} = {a_hit / n:.0%}")
    print(f"B（改写）命中 {b_hit}/{n} = {b_hit / n:.0%}")
    print(f"只有 A 对：{only_a} 条；只有 B 对：{only_b} 条（差 {only_b - only_a} 条）")
    if only_a + only_b:
        print("注：n 这么小，符号检验基本只能看方向；差距 <3 条不要下结论。")


def selftest() -> None:
    """不联网，只验合并/解析/打分逻辑。"""
    hits = [{"id": 1, "distance": 0.51}, {"id": 2, "distance": 0.62},
            {"id": 1, "distance": 0.71}, {"id": 3, "distance": 0.41}]
    merged = merge(hits, 5)
    assert [h["id"] for h in merged] == [1, 2, 3], merged
    assert merged[0]["distance"] == 0.71, merged       # 重复 id 保留最高分

    assert parse_routes('["围巾","香水","香薰"]') == ["围巾", "香水", "香薰"]
    assert parse_routes('好：\n["围巾", "香水"] 以上') == ["围巾", "香水"]
    assert parse_routes('围巾，香水、香薰') == ["围巾", "香水", "香薰"]
    assert parse_routes("没有合适的词") == []
    assert parse_routes('["围巾","围巾","香水"]') == ["围巾", "香水"]

    # 款式折叠：同名不同 SKU 只留相似度最高的一个
    names = {1: "工装直筒裤 复古水洗 0278", 2: "工装直筒裤 复古水洗 0242",
             3: "香薰蜡烛 大豆蜡 0031", 4: "北欧风落地台灯"}
    cands = [{"id": 1, "distance": 0.61}, {"id": 2, "distance": 0.60},
             {"id": 3, "distance": 0.40}, {"id": 4, "distance": 0.35}]
    assert [h["id"] for h in top_styles(cands, names, 5)] == [1, 3, 4]
    assert base_name("工装直筒裤 复古水洗 0278") == "工装直筒裤 复古水洗"
    assert base_name("冷萃咖啡液 6瓶装 0089") == "冷萃咖啡液 6瓶装"
    assert base_name("北欧风落地台灯") == "北欧风落地台灯"

    print("OK merge / parse_routes / 款式折叠 自检通过")
    print("补充：--score 的解析依赖 CSV 列，未做离线断言（避免用假文件污染目录）")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--selftest", action="store_true", help="不联网，只验逻辑")
    ap.add_argument("--score", action="store_true", help="读 CSV 里的 A_relevant/B_relevant 算命中率")
    ap.add_argument("--show", action="store_true", help="把已有 CSV 渲染成可读对照（补商品名）")
    ap.add_argument("--k", type=int, default=5, help="取前几件做人工判读，默认 5")
    args = ap.parse_args()

    if args.selftest:
        selftest()
    elif args.score:
        score()
    elif args.show:
        show()
    else:
        asyncio.run(run(args.k))
