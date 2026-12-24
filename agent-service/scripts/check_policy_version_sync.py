# -*- coding: utf-8 -*-
"""CI/本地检查：Python 政策 YAML policy_version 与 Java 默认版本必须一致。

用法：
    python scripts/check_policy_version_sync.py
    python scripts/check_policy_version_sync.py --java-root ..
    python scripts/check_policy_version_sync.py --policy app/policies/after_sale_policy.yaml --json
退出码：0=一致；1=版本不一致/缺少默认值；2=配置/路径错误。
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from app.after_sale_rules import PolicyConfigError  # noqa: E402
from app.policy_governance import check_version_sync  # noqa: E402


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="检查 Python 政策版本与 Java 默认版本是否一致")
    parser.add_argument("--java-root", default=None, help="Java 仓库根目录（默认按 JAVA_REPO_ROOT/兄弟目录定位）")
    parser.add_argument("--policy", default=None, help="Python 政策 YAML 路径（默认当前生效政策）")
    parser.add_argument("--json", action="store_true", help="输出 JSON 报告")
    args = parser.parse_args(argv)
    try:
        report = check_version_sync(policy_file=args.policy, java_root=args.java_root)
    except (PolicyConfigError, FileNotFoundError) as e:
        print(f"配置错误: {e}", file=sys.stderr)
        return 2
    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        checks = report["checks"]
        print("政策版本同步检查:")
        print(f"  Python policy_version       = {checks['python_yaml']}")
        print(f"  Java application.yaml 默认值 = {checks['java_application_yaml']}")
        print(f"  Java Service @Value 默认值   = {checks['java_service_default']}")
        print(f"  Python 政策文件              = {checks['python_policy_path']}")
        print(f"  Java application.yaml       = {checks['java_application_path']}")
        print(f"  Java Service               = {checks['java_service_path']}")
        if report["ok"]:
            print("RESULT: OK（三处版本一致）")
        else:
            print("RESULT: FAIL")
            for mismatch in report.get("mismatches") or []:
                print(f"  - {mismatch}")
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
