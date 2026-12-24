# -*- coding: utf-8 -*-
"""售后政策回归评测 CLI。

用法（在 agent-service 目录下）：
    python scripts/eval_after_sale_policy.py
    python scripts/eval_after_sale_policy.py --cases app/policies/eval/after_sale_policy_cases.yaml
    python scripts/eval_after_sale_policy.py --json-report data/after_sale_policy_eval.json
    python scripts/eval_after_sale_policy.py --verbose

退出码：0=全部通过；1=存在失败 case；2=金标集/政策文件配置错误。
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from app.after_sale_policy_eval import (  # noqa: E402
    DEFAULT_CASES_PATH,
    PolicyEvalError,
    run_regression,
)


def _print_report(report, *, verbose: bool) -> None:
    print(f"售后政策回归评测: {report.dataset_path}")
    print(f"policy_under_test={report.policy_under_test}")
    print(f"总计={report.total} 通过={report.passed} 失败={report.failed}")
    print("分类统计:")
    for category in sorted(report.by_category):
        bucket = report.by_category[category]
        print(f"  {category}: {bucket['passed']}/{bucket['total']} 通过")
    if verbose:
        print("明细:")
        for r in report.results:
            mark = "PASS" if r.passed else "FAIL"
            print(f"  [{mark}] {r.id} ({r.category}) -> {r.policy_file}")
            if not r.passed:
                for failure in r.failures:
                    print(f"         - {failure}")
    else:
        failed = [r for r in report.results if not r.passed]
        if failed:
            print("失败用例:")
            for r in failed:
                print(f"  - {r.id} ({r.category}) [{r.policy_file}]")
                for failure in r.failures:
                    print(f"      {failure}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="售后政策回归评测（确定性规则引擎金标回放）")
    parser.add_argument("--cases", default=str(DEFAULT_CASES_PATH), help="金标集 YAML 路径")
    parser.add_argument("--policy", default=None,
                        help="可选：覆盖默认被评测政策（相对 app/policies，如 after_sale_policy.yaml 或 draft 文件）")
    parser.add_argument("--json-report", default=None, help="可选：写出 JSON 报告路径")
    parser.add_argument("--verbose", action="store_true", help="打印全部用例明细")
    args = parser.parse_args(argv)

    try:
        report = run_regression(args.cases, policy_under_test=args.policy)
    except PolicyEvalError as e:
        print(f"配置错误: {e}", file=sys.stderr)
        return 2

    _print_report(report, verbose=args.verbose)
    if args.json_report:
        out = Path(args.json_report).expanduser()
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(
            json.dumps(report.model_dump(mode="json"), ensure_ascii=False, indent=2),
            encoding="utf-8",
        )
        print(f"JSON 报告已写入: {out}")
    return 0 if report.failed == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
