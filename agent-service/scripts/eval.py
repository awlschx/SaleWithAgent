"""金标评测运行器。

跑法（项目根目录）：
    python scripts/eval.py           # 只测检索层（绕过 LLM，用金标参数直接调工具）
    python scripts/eval.py --e2e     # 加测端到端层（走 agent，检查 LLM 抽参 + 命中）

前置条件：
    1. Java 服务在跑（回表/兜底要调它）
    2. uvicorn 必须停掉 —— Milvus Lite 单进程文件锁
    3. 端到端层想可复现，先把 app/llm.py 的 temperature 临时设 0
结果写 scripts/eval_result.csv，控制台打汇总。
"""
import argparse
import asyncio
import csv
import json
import sys
import time
from pathlib import Path
from unittest import result

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from dotenv import load_dotenv
load_dotenv(ROOT / ".env")

from langchain_core.messages import AIMessage, ToolMessage

from app.context import user_id_var
from app.http_client import close_client
from app.save_focus import parse_items, turn_tool_results
from app.search_ladder import stats_text
from app.tools import search_products

GOLDEN = ROOT / "scripts" / "golden.jsonl"
OUT = ROOT / "scripts" / "eval_result.csv"
TOP_N = 5


def load_cases():
    cases = []
    for line in GOLDEN.read_text(encoding="utf-8").splitlines():
        if line.strip():
            cases.append(json.loads(line))
    return cases


def judge(items, case):
    """命中判定：Top5 至少 1 个相关 id，且硬约束（价格）一票否决。"""
    relevant = set(case["relevant_ids"])
    top5 = [it["id"] for it in items[:TOP_N]]
    hit = bool(set(top5) & relevant)
    pmax = case.get("expect_slots", {}).get("price_max")
    violated = [it["id"] for it in items
                if pmax is not None and it["price"] > pmax]
    if violated:
        hit = False
    precision5 = len(set(top5) & relevant) / len(top5) if top5 else 0.0
    if not items:
        bucket = "empty_result"
    elif violated:
        bucket = "constraint_violation"
    elif not hit:
        bucket = "semantic_miss"
    else:
        bucket = ""
    return top5, hit, precision5, bucket


async def eval_retrieval(case):
    args = {"query": case["query"], **case.get("expect_slots", {})}
    t0 = time.perf_counter()
    text = await search_products.ainvoke(args)
    ms = int((time.perf_counter() - t0) * 1000)
    items = parse_items(text)


    if not items and "没有找到" not in str(text):
        return dict(layer="retrieval", actual_slots="", slots_ok="",
                    top5_ids="", hit=False, precision5=0.0,
                    latency_ms=ms, fail_bucket="tool_error")
    top5, hit, p5, bucket = judge(items, case)
    return dict(layer="retrieval", actual_slots="", slots_ok="",
                top5_ids=top5, hit=hit, precision5=round(p5, 2),
                latency_ms=ms, fail_bucket=bucket)


def slots_match(expect, actual):
    for k, v in expect.items():
        got = actual.get(k)
        if k in ("price_max", "price_min"):
            if got is None or float(got) != float(v):
                return False
        elif got != v:
            return False
    return True





async def eval_e2e(case):
    from app.graph import agent
    t0 = time.perf_counter()
    resp = await agent.ainvoke({"messages": [("user", case["query"])]})
    ms = int((time.perf_counter() - t0) * 1000)

    call_args, tool_texts = None, []
    all_tools, pending = [], set()
    for m in resp["messages"]:
        if isinstance(m, AIMessage):
            for tc in m.tool_calls or []:
                all_tools.append(tc["name"])
                if tc["name"] == "search_products":
                    if call_args is None:
                        call_args = tc["args"]
                    pending.add(tc["id"])
        elif isinstance(m, ToolMessage) and m.tool_call_id in pending:
            tool_texts.append(m.content)

    base = dict(layer="e2e", latency_ms=ms,
                tools_called=",".join(all_tools),
                resp_head=str(resp["messages"][-1].content).replace("\n", " ")[:80])
    if call_args is None:
        return {**base, "actual_slots": "", "slots_ok": False, "top5_ids": "",
                "hit": False, "precision5": 0.0, "fail_bucket": "no_tool"}
    expect = case.get("expect_slots", {})
    ok = slots_match(expect, call_args)
    items = parse_items("\n".join(str(t) for t in tool_texts))
    top5, hit, p5, bucket = judge(items, case)
    if not ok and not bucket:
        bucket = "slot_error"
    return {**base, "actual_slots": call_args, "slots_ok": ok, "top5_ids": top5,
            "hit": hit, "precision5": round(p5, 2), "fail_bucket": bucket}


async def main(run_e2e):
    # Java 内部接口要求有效用户 id（实测 X-User-Id: 0 会返回 400），别用 0
    user_id_var.set(8)
    cases = load_cases()
    rows = []
    for case in cases:
        row = {**case, **await eval_retrieval(case)}
        rows.append(row)
        print(f"[retrieval] {case['query']} hit={row['hit']} "
              f"bucket={row['fail_bucket'] or '-'} {row['latency_ms']}ms")
        if run_e2e:
            row = {**case, **await eval_e2e(case)}
            rows.append(row)
            print(f"[e2e]       {case['query']} hit={row['hit']} "
                  f"slots_ok={row['slots_ok']} bucket={row['fail_bucket'] or '-'}")

    fields = ["query", "type", "layer", "expect_slots", "actual_slots",
              "slots_ok", "top5_ids", "hit", "precision5", "latency_ms", "fail_bucket",
              "tools_called", "resp_head"]
    with OUT.open("w", newline="", encoding="utf-8-sig") as f:
        w = csv.DictWriter(f, fieldnames=fields, extrasaction="ignore")
        w.writeheader()
        for r in rows:
            r = {**r, "expect_slots": json.dumps(r["expect_slots"], ensure_ascii=False),
                 "actual_slots": json.dumps(r["actual_slots"], ensure_ascii=False)
                 if r["actual_slots"] else "",
                 "top5_ids": json.dumps(r["top5_ids"])}
            w.writerow(r)

    print("\n========== 汇总 ==========")
    for layer in ("retrieval", "e2e"):
        lr = [r for r in rows if r["layer"] == layer]
        if not lr:
            continue
        hits = sum(r["hit"] for r in lr)
        avg = sum(r["latency_ms"] for r in lr) // len(lr)
        print(f"{layer}: 命中 {hits}/{len(lr)} = {hits / len(lr):.0%}  平均延迟 {avg}ms")
        buckets = {}
        for r in lr:
            if r["fail_bucket"]:
                buckets[r["fail_bucket"]] = buckets.get(r["fail_bucket"], 0) + 1
        for b, n in sorted(buckets.items(), key=lambda x: -x[1]):
            print(f"  {b}: {n}")
    print(f"\n{stats_text()}")          # N2 阶梯各级触发率：L0 为不降级，其余为降级档
    print(f"\nCSV 已写入 {OUT}")
    await close_client()


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--e2e", action="store_true", help="加测端到端层（走 agent，烧 token）")
    asyncio.run(main(ap.parse_args().e2e))