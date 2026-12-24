# -*- coding: utf-8 -*-
"""售后政策发布流水线（本地/CI 可执行）：

    政策门禁（版本 + Java 元数据规则对齐 + 冲突 + 回归）
    → 重建/校验 RAG 索引（绑定 policy_version + 政策 SHA-256 的回执）
    → 归档快照
    → 写入发布 manifest
    → 输出灰度/回滚指引

关键约束：
- 未通过门禁绝不归档/重建索引/发布；
- 未完成当前政策哈希对应的 RAG 重建回执与在线索引校验，绝不允许发布；
- --dry-run 只做门禁与计划输出，不重建索引、不归档、不写 manifest。

用法（在 agent-service 根目录）：
    python scripts/policy_release.py --dry-run
    python scripts/policy_release.py --build-index
    python scripts/policy_release.py --policy app/policies/after_sale_policy.yaml --no-archive
注意：--build-index 需要先停止占用 data/milvus.db 的 Python 服务，脚本不会自动杀进程。
灰度：用 AFTER_SALE_POLICY_FILE 指向候选文件，只在小流量实例启动候选版本 + 对应索引；
观察 agent_after_sale_precheck / RAG / planner / fallback 指标后再切全量；回滚用 archive 快照 + 重建索引。
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from app.after_sale_rules import PolicyConfigError  # noqa: E402
from app.policy_governance import (  # noqa: E402
    default_policy_file,
    release_policy,
)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="售后政策发布流水线（门禁→RAG重建/校验→归档→发布manifest→灰度指引）")
    parser.add_argument("--policy", default=None, help="待发布政策 YAML（默认当前生效政策）")
    parser.add_argument("--java-root", default=None, help="Java 仓库根目录")
    parser.add_argument("--cases", default=None, help="政策回归金标集 YAML")
    parser.add_argument("--dry-run", action="store_true", help="只做检查和输出计划，不归档/不重建索引/不写manifest")
    parser.add_argument("--no-archive", action="store_true", help="跳过归档")
    parser.add_argument("--build-index", action="store_true", help="检查通过后执行 python -m app.create_policy_milvus 并校验索引")
    parser.add_argument("--manifest", default=None, help="发布 manifest 输出路径（默认 data/policy_release_manifest.json）")
    parser.add_argument("--eval-report", default=None, help="政策回归 JSON 报告输出路径")
    parser.add_argument("--json-report", default=None, help="发布报告 JSON 输出路径")
    args = parser.parse_args(argv)

    policy_file = Path(args.policy).expanduser().resolve() if args.policy else default_policy_file()
    try:
        report = release_policy(
            policy_file,
            java_root=args.java_root,
            cases_path=args.cases,
            dry_run=args.dry_run,
            build_index=args.build_index,
            no_archive=args.no_archive,
            manifest_path=args.manifest,
            eval_report=args.eval_report,
        )
    except PolicyConfigError as e:
        print(f"配置错误: {e}", file=sys.stderr)
        return 2
    except Exception as e:  # noqa: BLE001
        print(f"配置错误: {type(e).__name__}: {e}", file=sys.stderr)
        return 2

    print("=== 售后政策发布流水线 ===")
    gate = report.get("gate") or {}
    print("[1/4] 门禁（版本/规则元数据对齐/冲突/回归）:", "PASS" if gate.get("ok") else "FAIL")
    if not gate.get("ok"):
        print("  版本同步:", gate.get("version_sync"))
        print("  规则对齐:", gate.get("rule_alignment"))
        print("  冲突摘要:", (gate.get("conflicts") or {}).get("summary"))
        print("  回归退出码:", (gate.get("regression") or {}).get("returncode"))
    if report.get("dry_run"):
        print("[2/4] RAG 索引:", "dry-run 计划（发布时必须执行/校验 RAG 重建回执与在线索引）")
        print("[3/4] 归档:", "dry-run 不归档")
        print("[4/4] 发布 manifest:", "dry-run 不写 manifest")
    else:
        index_build = report.get("index_build")
        if args.build_index:
            print("[2/4] RAG 索引重建:", "PASS" if (index_build or {}).get("ok") else "FAIL")
        else:
            print("[2/4] RAG 索引重建: 未执行（校验已有回执+在线索引）")
        verify = report.get("index_verification") or {}
        print("      RAG 索引校验:", "PASS" if verify.get("ok") else "FAIL",
              f"(phase={verify.get('phase')})")
        archive = report.get("archive")
        print("[3/4] 归档:", "完成" if archive else "未归档")
        print("[4/4] 发布 manifest:", (report.get("manifest") or {}).get("path") or "未写入")
    if report.get("error"):
        print("ERROR:", report["error"])
    print("RESULT:", "PASS" if report.get("ok") else "FAIL")
    if report.get("next_steps"):
        print("灰度/回滚指引:")
        for step in report["next_steps"]:
            print("  -", step)

    if args.json_report:
        out = Path(args.json_report).expanduser()
        out.parent.mkdir(parents=True, exist_ok=True)
        import json
        out.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"发布报告已写入: {out}")
    return 0 if report.get("ok") else 1


if __name__ == "__main__":
    raise SystemExit(main())
