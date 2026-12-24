# -*- coding: utf-8 -*-
"""售后政策规则冲突/覆盖分析 CLI。

用法：
    python scripts/analyze_policy_conflicts.py
    python scripts/analyze_policy_conflicts.py --policy app/policies/after_sale_policy.yaml --json
    python scripts/analyze_policy_conflicts.py --fail-on-overlap
退出码：0=无硬问题（可选 --fail-on-overlap 时要求也无部分重叠）；1=存在硬问题/重叠；2=配置错误。
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from app.after_sale_rules import PolicyConfigError, load_policy  # noqa: E402
from app.policy_analysis import analyze_policy_conflicts  # noqa: E402


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="售后政策规则冲突/遮蔽/不可达静态分析")
    parser.add_argument("--policy", default=None, help="政策 YAML 路径（默认当前生效政策）")
    parser.add_argument("--json", action="store_true", help="输出 JSON 报告")
    parser.add_argument("--fail-on-overlap", action="store_true",
                        help="把部分重叠也视为失败（默认只硬失败 shadowed/unreachable/同优先级重叠）")
    args = parser.parse_args(argv)
    try:
        policy = load_policy(args.policy)
        report = analyze_policy_conflicts(policy)
    except PolicyConfigError as e:
        print(f"配置错误: {e}", file=sys.stderr)
        return 2
    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        print(f"政策规则冲突分析: policy={policy.policy_id} version={policy.policy_version} "
              f"rules={report['rule_count']} enabled={report['enabled_rule_count']}")
        summary = report["summary"]
        print(f"摘要: shadowed={summary['shadowed']} unreachable={summary['unreachable']} "
              f"overlap={summary['overlap']} same_priority_overlap={summary['same_priority_overlap']} "
              f"analysis_skipped={summary['analysis_skipped']}")
        for issue in report["issues"]:
            if issue["type"] == "overlap":
                continue
            print(f"[{issue['severity'].upper()}] {issue['type']}: {issue['message']}")
            if issue.get("example"):
                print(f"    示例赋值: {json.dumps(issue['example'], ensure_ascii=False)}")
        if summary["overlap"]:
            print(f"部分重叠警告 {summary['overlap']} 条（高优先级会在部分场景抢先命中，需评审是否为预期设计）：")
            for issue in report["issues"]:
                if issue["type"] == "overlap":
                    print(f"  - {issue['higher_rule_id']} > {issue['rule_id']}: "
                          f"{issue['overlap_assignments']}/{issue['lower_satisfying_assignments']} "
                          f"(ratio={issue['overlap_ratio']}) example={json.dumps(issue.get('example'), ensure_ascii=False)}")
    ok = report["ok"]
    if args.fail_on_overlap and report["summary"]["overlap"] > 0:
        ok = False
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
