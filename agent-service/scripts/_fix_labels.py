"""临时脚本：按用户批准的口径修正 5 条金标标注。"""
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
items = json.load(open(ROOT / "scripts" / "_catalog.json", encoding="utf-8"))


def ids(name_kw, pmin=None, pmax=None):
    out = []
    for p in items:
        if name_kw not in p["name"]:
            continue
        price = float(p["price"])
        if pmin is not None and price < pmin:
            continue
        if pmax is not None and price > pmax:
            continue
        out.append(p["id"])
    return sorted(out)


earphones_300 = sorted(set(ids("无线蓝牙耳机", pmax=300) + ids("专业跑步耳机", pmax=300)))

fixes = {
    "300以内跑步耳机": {
        "expect_slots": {"price_max": 300},
        "relevant_ids": earphones_300,
    },
    "便宜点的耳机": {
        "relevant_ids": earphones_300,
    },
    "学生党宿舍好物": {
        "relevant_ids": sorted(ids("收纳箱", pmax=200) + ids("落地台灯", pmax=200)
                               + ids("保温杯", pmax=250)),
    },
    "平价大碗的护肤品": {
        "relevant_ids": sorted(ids("洁面乳", pmax=150) + ids("面膜", pmax=150)
                               + ids("润唇膏", pmax=150) + ids("卸妆水", pmax=150)),
    },
    "便宜点的咖啡": {
        "relevant_ids": sorted(ids("挂耳咖啡", pmax=80) + ids("冷萃咖啡液", pmax=80)
                               + ids("拿铁粉", pmax=80)),
    },
}

golden = ROOT / "scripts" / "golden.jsonl"
cases = [json.loads(l) for l in golden.read_text(encoding="utf-8").splitlines() if l.strip()]
for c in cases:
    if c["query"] in fixes:
        c.update(fixes[c["query"]])
        print(f"fixed: {c['query']} 答案数={len(c['relevant_ids'])} slots={c['expect_slots']}")
golden.write_text("".join(json.dumps(c, ensure_ascii=False) + "\n" for c in cases),
                  encoding="utf-8")
print(f"total={len(cases)}")