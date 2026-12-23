"""临时脚本：拉全量商品目录供金标标注用，产物 scripts/_catalog.json。"""
import json
import sys
from pathlib import Path

import httpx
from dotenv import load_dotenv
import os

ROOT = Path(__file__).resolve().parent.parent
load_dotenv(ROOT / ".env")

base = os.environ["JAVA_BASE_URL"]
token = os.environ["INTERNAL_TOKEN"].strip('"')

items = []
after = 0
with httpx.Client(trust_env=False, timeout=15) as c:
    while True:
        r = c.get(f"{base}/internal/products/all",
                  params={"currentProductId": after, "limit": 500},
                  headers={"X-Internal-Token": token, "X-User-Id": "0"})
        r.raise_for_status()
        batch = r.json()["data"]["items"]
        if not batch:
            break
        items.extend(batch)
        after = batch[-1]["id"]

(ROOT / "scripts" / "_catalog.json").write_text(
    json.dumps(items, ensure_ascii=False), encoding="utf-8")

cats = {}
for p in items:
    cats.setdefault(p["category"], []).append(p)
print(f"total={len(items)}")
for cat, ps in cats.items():
    prices = [float(p["price"]) for p in ps]
    print(f"\n== {cat} n={len(ps)} price {min(prices)}-{max(prices)}")
    names = sorted({p["name"].split(" 0")[0] for p in ps})
    for n in names[:25]:
        print("  ", n)