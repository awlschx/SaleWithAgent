# -*- coding: utf-8 -*-
"""CI 政策治理门禁（Python YAML / Java 默认版本 / 回归 CLI / 规则冲突分析）。

用法（在 agent-service 根目录）：
    python scripts/ci_policy_gate.py --java-root .. \
        --json-report data/policy_governance_ci_report.json
退出码：0=全部通过；1=门禁失败；2=配置/路径错误。
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from app.policy_governance import run_ci_gate  # noqa: E402


def _print_gate(report: dict) -> None:
    print("=== 政策治理 CI 门禁 ===")
    if report.get("error"):
        print(f"配置错误: {report['error']}")
        return
    version = report["version_sync"]
    print("[1/4] 版本同步:", "OK" if version["ok"] else "FAIL")
    checks = version["checks"]
    print(f"      Python={checks['python_yaml']} JavaYaml={checks['java_application_yaml']} "
          f"JavaService={checks['java_service_default']}")
    for mismatch in version.get("mismatches") or []:
        print(f"      - {mismatch}")
    alignment = report.get("rule_alignment") or {}
    print("[2/4] Java 规则元数据对齐:", "OK" if alignment.get("ok") else "FAIL")
    if alignment.get("checks"):
        print(f"      PythonRules={alignment['checks'].get('python_rule_count')} "
              f"JavaMetadataRules={alignment['checks'].get('java_rule_count')} "
              f"metadata={alignment['checks'].get('metadata_path')}")
    for mismatch in alignment.get("mismatches") or []:
        print(f"      - {mismatch}")
    conflicts = report["conflicts"]
    summary = conflicts["summary"]
    print("[3/4] 规则冲突/覆盖:", "OK" if conflicts["ok"] else "FAIL",
          f"(shadowed={summary['shadowed']} unreachable={summary['unreachable']} "
          f"overlap={summary['overlap']} same_priority={summary['same_priority_overlap']} "
          f"skipped={summary['analysis_skipped']})")
    regression = report["regression"]
    print("[4/4] 政策回归评测 CLI:", "OK" if regression["ok"] else "FAIL",
          f"(exit={regression['returncode']})")
    print(regression.get("stdout") or "")
    if regression.get("stderr"):
        print("评测 stderr:", regression["stderr"])
    print("RESULT:", "PASS" if report["ok"] else "FAIL")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="CI 政策治理门禁")
    parser.add_argument("--java-root", default=None, help="Java 仓库根目录")
    parser.add_argument("--policy", default=None, help="Python 政策 YAML（默认当前生效政策）")
    parser.add_argument("--cases", default=None, help="政策回归金标集 YAML")
    parser.add_argument("--eval-report", default=None, help="政策回归 JSON 报告输出路径")
    parser.add_argument("--json-report", default=None, help="门禁 JSON 报告输出路径")
    args = parser.parse_args(argv)
    try:
        report = run_ci_gate(
            java_root=args.java_root, policy_file=args.policy,
            cases_path=args.cases, eval_report=args.eval_report,
        )
    except Exception as e:  # noqa: BLE001 - CI 边界要输出清晰配置错误
        print(f"配置错误: {type(e).__name__}: {e}", file=sys.stderr)
        return 2
    _print_gate(report)
    if args.json_report:
        out = Path(args.json_report).expanduser()
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"门禁报告已写入: {out}")
    if report.get("error"):
        return 2
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
