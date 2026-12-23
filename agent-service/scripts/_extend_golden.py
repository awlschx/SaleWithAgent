"""临时脚本：基于 _catalog.json 生成扩展金标，保留已有 6 条，追加 14 条。"""
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
items = json.load(open(ROOT / "scripts" / "_catalog.json", encoding="utf-8"))


def ids(name_kw, cat=None, pmin=None, pmax=None):
    out = []
    for p in items:
        if name_kw not in p["name"]:
            continue
        if cat and p["category"] != cat:
            continue
        price = float(p["price"])
        if pmin is not None and price < pmin:
            continue
        if pmax is not None and price > pmax:
            continue
        out.append(p["id"])
    return sorted(out)


new = []

# ---- 约束型 +5 ----
new.append({"query": "100元以内的洁面乳", "type": "约束型",
            "expect_slots": {"category": "美妆", "price_max": 100},
            "relevant_ids": ids("洁面乳", pmax=100)})
new.append({"query": "400元以上的降噪耳机", "type": "约束型",
            "expect_slots": {"category": "数码", "price_min": 400},
            "relevant_ids": ids("无线蓝牙耳机", pmin=400)})
new.append({"query": "200以内的跑步鞋", "type": "约束型",
            "expect_slots": {"category": "运动", "price_max": 200},
            "relevant_ids": ids("跑鞋", pmax=200)})
new.append({"query": "50元以下的挂耳咖啡", "type": "约束型",
            "expect_slots": {"category": "食品", "price_max": 50},
            "relevant_ids": ids("挂耳咖啡", pmax=50)})
new.append({"query": "150以内的轻薄羽绒服", "type": "约束型",
            "expect_slots": {"category": "服饰", "price_max": 150},
            "relevant_ids": ids("羽绒服", pmax=150)})

# ---- 语义型 +6（人工口径，见交付说明）----
new.append({"query": "送女朋友的礼物", "type": "语义型", "expect_slots": {},
            "relevant_ids": ids("香薰蜡烛", pmax=200) + ids("玻尿酸精华", pmax=200)
                          + ids("四件套", pmax=200)})
new.append({"query": "跑步用的装备", "type": "语义型", "expect_slots": {},
            "relevant_ids": ids("跑鞋") + ids("速干运动T恤") + ids("专业跑步耳机")
                          + ids("跳绳") + ids("运动水壶") + ids("无线蓝牙耳机")})
new.append({"query": "办公室提神喝什么", "type": "语义型", "expect_slots": {},
            "relevant_ids": ids("挂耳咖啡") + ids("咖啡豆") + ids("冷萃咖啡液")
                          + ids("拿铁粉")})
new.append({"query": "给爸妈买实用的东西", "type": "语义型", "expect_slots": {},
            "relevant_ids": ids("保温杯", pmax=200) + ids("护颈枕", pmax=200)
                          + ids("智能手环", pmax=250)})
new.append({"query": "学生党宿舍好物", "type": "语义型", "expect_slots": {},
            "relevant_ids": ids("收纳箱", pmax=200) + ids("落地台灯", pmax=200)
                          + ids("保温杯", pmax=150)})
new.append({"query": "夏天户外防晒", "type": "语义型", "expect_slots": {},
            "relevant_ids": ids("防晒隔离乳") + ids("冲锋衣")})

# ---- 模糊型 +3（修法A：不要求LLM猜价格，界线落在答案集）----
new.append({"query": "高端一点的台灯", "type": "模糊约束型", "expect_slots": {},
            "relevant_ids": ids("落地台灯", pmin=300)})
new.append({"query": "平价大碗的护肤品", "type": "模糊约束型", "expect_slots": {},
            "relevant_ids": ids("洁面乳", pmax=150) + ids("面膜", pmax=150)
                          + ids("润唇膏", pmax=150)})
new.append({"query": "便宜点的咖啡", "type": "模糊约束型", "expect_slots": {},
            "relevant_ids": ids("挂耳咖啡", pmax=60) + ids("冷萃咖啡液", pmax=60)
                          + ids("拿铁粉", pmax=60)})

golden = ROOT / "scripts" / "golden.jsonl"
existing = [json.loads(l) for l in golden.read_text(encoding="utf-8").splitlines() if l.strip()]
all_cases = existing + new
golden.write_text("".join(json.dumps(c, ensure_ascii=False) + "\n" for c in all_cases),
                  encoding="utf-8")

for c in new:
    print(f"{c['type']} | {c['query']} | 答案数={len(c['relevant_ids'])}")
print(f"total={len(all_cases)}")

# 决策点：运动类目的专业跑步耳机 ≤300
sport = ids("专业跑步耳机", pmax=300)
print(f"\n[决策点] 专业跑步耳机(运动) ≤300 共{len(sport)}个: {sport[:10]}...")