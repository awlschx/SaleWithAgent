# -*- coding: utf-8 -*-
"""N2 检索阶梯降级的纯逻辑自检（不碰 Milvus / Java / 网络）。

    python scripts/test_search_ladder.py

覆盖：阶梯形状、价格条件永不丢失、select 对空结果的容错、降级提示文案、触发率计数。
"""
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from app import search_ladder as sl  # noqa: E402


def check_ladder_shape():
    ladder = sl.build_ladder(category="数码", price_max=300, price_min=100)
    assert [a.level for a in ladder] == [0, 1, 2, 3], ladder
    assert ladder[0].filt == 'price <= 300 and price >= 100 and category == "数码"', ladder[0].filt
    for att in ladder[1:]:
        assert "category" not in att.filt, att
        # 价格是硬约束：任何一档都不能丢
        assert "price <= 300" in att.filt and "price >= 100" in att.filt, att
    assert [a.threshold for a in ladder] == [0.30, 0.30, 0.20, 0.20]
    assert [a.limit for a in ladder] == [50, 50, 50, 200]

    # 没有分类时没有 L1 可放宽
    no_cat = sl.build_ladder(category=None, price_max=300)
    assert [a.level for a in no_cat] == [0, 2, 3], no_cat
    assert all("category" not in a.filt for a in no_cat)

    # 全空槽位：不过滤，但阈值/limit 阶梯仍在
    bare = sl.build_ladder()
    assert bare[0].filt == "", bare[0].filt
    assert bare[2].threshold == sl.SIM_THRESHOLD_FLOOR


def check_select():
    assert sl.select([], 0.3) == []
    assert sl.select([[]], 0.3) == []            # pymilvus 无结果时可能是 [[]]
    rows = [[{"id": 1, "distance": 0.5}, {"id": 2, "distance": 0.31},
             {"id": 3, "distance": 0.29}]]
    assert [h["id"] for h in sl.select(rows, 0.3)] == [1, 2]
    assert [h["id"] for h in sl.select(rows, 0.2)] == [1, 2, 3]

    # 截断上限
    many = [[{"id": i, "distance": 0.9} for i in range(sl.KEEP + 5)]]
    assert len(sl.select(many, 0.3)) == sl.KEEP


def check_note():
    ladder = sl.build_ladder(category="服饰", price_max=200)
    assert sl.degrade_note(ladder[0], True, True) == ""
    l1 = sl.degrade_note(ladder[1], True, True)
    l2 = sl.degrade_note(ladder[2], True, True)
    l3 = sl.degrade_note(ladder[3], True, True)
    assert "分类" in l1 and "相关度" not in l1, l1
    assert "分类" in l2 and "相关度门槛" in l2 and "候选范围" not in l2, l2
    assert "候选范围" in l3, l3
    assert "价格条件未放宽" in l1
    # 没有价格约束时不该提"价格未放宽"
    assert "价格" not in sl.degrade_note(ladder[1], True, False)


def check_stats():
    sl.reset_stats()
    for lv in (0, 0, 0, 1, 2, 3):
        sl.record(lv)
    snap = sl.fallback_stats()
    assert snap["total"] == 6, snap
    assert snap["by_level"] == {0: 3, 1: 1, 2: 1, 3: 1}, snap
    assert abs(snap["trigger_rate"] - 0.5) < 1e-9, snap
    assert "L0=3(50%)" in snap["text"], snap["text"]
    sl.reset_stats()
    assert sl.fallback_stats()["total"] == 0


if __name__ == "__main__":
    for fn in (check_ladder_shape, check_select, check_note, check_stats):
        fn()
        print(f"OK {fn.__name__}")
    print("阶梯逻辑自检全部通过")
