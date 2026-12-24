# -*- coding: utf-8 -*-
"""政策治理自检：版本同步 CI 检查、冲突/遮蔽分析、回归 CLI 门禁、发布归档与灰度脚本。"""
import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

import yaml  # noqa: E402

from app.after_sale_rules import PolicyConfigError, get_policy, load_policy  # noqa: E402
from app import policy_rag  # noqa: E402
from app.policy_analysis import analyze_policy_conflicts  # noqa: E402
from app.policy_governance import (  # noqa: E402
    archive_policy,
    check_rule_metadata_alignment,
    check_version_sync as check_version_sync_report,
    policy_file_sha256,
    release_policy,
    resolve_java_root,
    run_ci_gate,
    verify_index_receipt,
    write_index_receipt,
)
import app.policy_governance as pg  # noqa: E402

JAVA_ROOT = None


def _java_root_or_skip() -> Path | None:
    global JAVA_ROOT
    if JAVA_ROOT is not None:
        return JAVA_ROOT
    try:
        JAVA_ROOT = resolve_java_root(None)
    except Exception as e:
        print(f"SKIP Java 仓库不在本机/CI 未 checkout: {e}")
        JAVA_ROOT = None
    return JAVA_ROOT


def _java_metadata(version: str | None = None) -> dict:
    policy = get_policy()
    error_codes = {"AS-003": "AFTER_SALE_DUPLICATED"}
    return {
        "schema_version": 1,
        "policy_id": policy.policy_id,
        "policy_version": version or policy.policy_version,
        "timezone": policy.timezone,
        "receive_window_hours": 168,
        "defaults": {
            "decision": policy.defaults.decision,
            "reason_code": policy.defaults.reason_code,
            "message": policy.defaults.message,
        },
        "rules": [
            {
                "id": r.id,
                "title": r.title,
                "priority": r.priority,
                "enabled": r.enabled,
                "when": r.when.model_dump(by_alias=True, exclude_none=True),
                "decision": r.decision,
                "reason_code": r.reason_code,
                "message": r.message,
                "error_code": error_codes.get(r.id, "AFTER_SALE_NOT_ALLOWED"),
            }
            for r in policy.rules
        ],
    }


def _write_fake_java(root: Path, app_version: str, svc_version: str,
                     *, metadata_version: str | None = None,
                     metadata_override=None) -> None:
    (root / "src" / "main" / "resources").mkdir(parents=True, exist_ok=True)
    (root / "src" / "main" / "resources" / "application.yaml").write_text(
        "app:\n  after-sale:\n    policy-version: ${AFTER_SALE_POLICY_VERSION:"
        + app_version + "}\n", encoding="utf-8",
    )
    svc_dir = root / "src" / "main" / "java" / "com" / "chx" / "saleswithagent" / "Service" / "Impl"
    svc_dir.mkdir(parents=True, exist_ok=True)
    (svc_dir / "AfterSaleServiceImpl.java").write_text(
        '@Value("${app.after-sale.policy-version:' + svc_version + '}")\n', encoding="utf-8",
    )
    meta = _java_metadata(metadata_version or app_version)
    if metadata_override is not None:
        metadata_override(meta)
    meta_dir = root / "src" / "main" / "resources" / "after-sale"
    meta_dir.mkdir(parents=True, exist_ok=True)
    (meta_dir / "after-sale-rules.json").write_text(
        json.dumps(meta, ensure_ascii=False, indent=2), encoding="utf-8",
    )


def _policy_yaml(rules: list[dict]) -> str:
    data = {
        "schema_version": 1,
        "policy_id": "test-policy",
        "policy_version": "test-1",
        "effective_from": "2026-01-01T00:00:00+08:00",
        "timezone": "Asia/Shanghai",
        "defaults": {
            "decision": "ineligible", "reason_code": "DEFAULT",
            "message": "不允许", "citation": "默认条款", "guidance": "联系人工",
        },
        "rules": rules,
    }
    return yaml.safe_dump(data, allow_unicode=True, sort_keys=False)


def _rule(rule_id: str, priority: int, when: dict) -> dict:
    return {
        "id": rule_id, "title": rule_id, "priority": priority, "when": when,
        "decision": "eligible", "reason_code": rule_id + "_OK",
        "message": "符合", "citation": "条款", "guidance": "引导",
    }


def check_version_sync_checks():
    real = _java_root_or_skip()
    if real is not None:
        report = check_version_sync_report(java_root=real)
        assert report["ok"], report
        assert report["checks"]["python_yaml"] == get_policy().policy_version
    # 用临时 Java 仓库验证“不一致直接失败”和占位符无默认值
    with tempfile.TemporaryDirectory() as td:
        fake = Path(td)
        _write_fake_java(fake, get_policy().policy_version, get_policy().policy_version)
        assert check_version_sync_report(java_root=fake)["ok"] is True
        _write_fake_java(fake, "1999-01-01", get_policy().policy_version)
        report = check_version_sync_report(java_root=fake)
        assert report["ok"] is False and report["mismatches"], report
        (fake / "src" / "main" / "resources" / "application.yaml").write_text(
            "app:\n  after-sale:\n    policy-version: ${AFTER_SALE_POLICY_VERSION}\n", encoding="utf-8",
        )
        report = check_version_sync_report(java_root=fake)
        assert report["ok"] is False and any("没有静态默认值" in m for m in report["mismatches"]), report

        # CLI：不一致退出码 1
        proc = subprocess.run(
            [sys.executable, str(ROOT / "scripts" / "check_policy_version_sync.py"),
             "--java-root", str(fake)],
            cwd=str(ROOT), capture_output=True, text=True, encoding="utf-8", errors="replace",
        )
        assert proc.returncode == 1, proc.stdout + proc.stderr
        # 元数据规则对齐：同版本下篡改 AS-201 decision 必须失败
        _write_fake_java(fake, get_policy().policy_version, get_policy().policy_version)
        assert check_rule_metadata_alignment(java_root=fake)["ok"] is True

        def corrupt_rule(meta):
            for rule in meta["rules"]:
                if rule["id"] == "AS-201":
                    rule["decision"] = "ineligible"

        _write_fake_java(fake, get_policy().policy_version, get_policy().policy_version,
                         metadata_override=corrupt_rule)
        alignment = check_rule_metadata_alignment(java_root=fake)
        assert alignment["ok"] is False and any("AS-201.decision" in m for m in alignment["mismatches"]), alignment
    if real is not None:
        assert check_rule_metadata_alignment(java_root=real)["ok"] is True
        proc = subprocess.run(
            [sys.executable, str(ROOT / "scripts" / "check_policy_version_sync.py"),
             "--java-root", str(real)],
            cwd=str(ROOT), capture_output=True, text=True, encoding="utf-8", errors="replace",
        )
        assert proc.returncode == 0, proc.stdout + proc.stderr
    print("OK 政策版本同步：Python YAML / Java application.yaml / @Value 默认值一致；不一致退出 1")


def check_conflict_analysis_checks():
    policy = get_policy()
    report = analyze_policy_conflicts(policy)
    assert report["ok"] and report["summary"]["shadowed"] == 0
    assert report["summary"]["unreachable"] == 0 and report["summary"]["analysis_skipped"] == 0
    assert report["summary"]["overlap"] > 0  # 当前存在预期内的优先级部分重叠，作为评审 warning

    with tempfile.TemporaryDirectory() as td:
        high = _rule("HIGH", 100, {"fact": "order.status", "op": "eq", "value": "已完成"})
        low = _rule("LOW", 50, {"all": [
            {"fact": "order.status", "op": "eq", "value": "已完成"},
            {"fact": "order.order_type", "op": "eq", "value": 0},
        ]})
        p = Path(td) / "shadow.yaml"
        p.write_text(_policy_yaml([high, low]), encoding="utf-8")
        r = analyze_policy_conflicts(load_policy(p))
        assert r["ok"] is False and r["summary"]["shadowed"] >= 1, r["summary"]
        assert any(i["type"] == "shadowed" and i["rule_id"] == "LOW" for i in r["issues"])

        impossible = _rule("IMPOSSIBLE", 10, {"all": [
            {"fact": "order.status", "op": "eq", "value": "已完成"},
            {"fact": "order.status", "op": "eq", "value": "待发货"},
        ]})
        p2 = Path(td) / "unreachable.yaml"
        p2.write_text(_policy_yaml([impossible]), encoding="utf-8")
        r2 = analyze_policy_conflicts(load_policy(p2))
        assert r2["ok"] is False and any(i["type"] == "unreachable" for i in r2["issues"]), r2

        same_priority_a = _rule("A", 100, {"fact": "order.status", "op": "eq", "value": "已完成"})
        same_priority_b = _rule("B", 100, {"fact": "order.status", "op": "eq", "value": "已完成"})
        p3 = Path(td) / "same.yaml"
        p3.write_text(_policy_yaml([same_priority_a, same_priority_b]), encoding="utf-8")
        r3 = analyze_policy_conflicts(load_policy(p3))
        assert r3["ok"] is False and any(i["type"] == "same_priority_overlap" for i in r3["issues"]), r3

    proc = subprocess.run(
        [sys.executable, str(ROOT / "scripts" / "analyze_policy_conflicts.py"), "--json"],
        cwd=str(ROOT), capture_output=True, text=True, encoding="utf-8", errors="replace",
    )
    assert proc.returncode == 0, proc.stdout + proc.stderr
    data = json.loads(proc.stdout)
    assert data["summary"]["shadowed"] == 0 and data["summary"]["overlap"] > 0
    print("OK 规则冲突/遮蔽分析：当前无硬问题；合成 SHADOWED/UNREACHABLE/同优先级重叠可检出")


def check_ci_gate_and_release_checks():
    real = _java_root_or_skip()
    if real is None:
        print("SKIP CI 门禁（缺 Java 仓库）")
        return
    with tempfile.TemporaryDirectory() as td:
        eval_report = Path(td) / "eval.json"
        gate_report_path = Path(td) / "gate.json"
        report = run_ci_gate(java_root=real, eval_report=eval_report)
        assert report["ok"], {k: report[k] for k in ("version_sync", "rule_alignment", "regression") if report.get(k)}
        assert report["conflicts"]["ok"] and report["version_sync"]["ok"]
        assert report["rule_alignment"]["ok"]
        assert report["regression"]["ok"] and report["regression"]["returncode"] == 0
        assert report["regression"]["command"][1].endswith("eval_after_sale_policy.py")
        assert eval_report.is_file() and json.loads(eval_report.read_text(encoding="utf-8"))["failed"] == 0

        proc = subprocess.run(
            [sys.executable, str(ROOT / "scripts" / "ci_policy_gate.py"),
             "--java-root", str(real), "--json-report", str(gate_report_path)],
            cwd=str(ROOT), capture_output=True, text=True, encoding="utf-8", errors="replace",
        )
        assert proc.returncode == 0, proc.stdout + proc.stderr
        gate = json.loads(gate_report_path.read_text(encoding="utf-8"))
        assert gate["ok"] and gate["regression"]["ok"]

        # 版本不一致时 gate 必须失败（退出码 1）
        fake = Path(td) / "fake_java"
        _write_fake_java(fake, "1999-01-01", "1999-01-01")
        proc = subprocess.run(
            [sys.executable, str(ROOT / "scripts" / "ci_policy_gate.py"), "--java-root", str(fake)],
            cwd=str(ROOT), capture_output=True, text=True, encoding="utf-8", errors="replace",
        )
        assert proc.returncode == 1, proc.stdout + proc.stderr

        # 归档：dry-run 不落盘；真实归档幂等；同版本不同内容拒绝覆盖
        archive_dir = Path(td) / "archive"
        plan = archive_policy(ROOT / "app" / "policies" / "after_sale_policy.yaml",
                              archive_dir=archive_dir, dry_run=True)
        assert plan["would_archive"] and not archive_dir.exists()
        result = archive_policy(ROOT / "app" / "policies" / "after_sale_policy.yaml",
                                archive_dir=archive_dir, dry_run=False)
        assert result["archived"] and result["path"] and Path(result["path"]).is_file()
        again = archive_policy(ROOT / "app" / "policies" / "after_sale_policy.yaml",
                               archive_dir=archive_dir, dry_run=False)
        assert again["already_exists"] and not again["archived"]
        tampered = Path(td) / "tampered.yaml"
        tampered.write_text(
            (ROOT / "app" / "policies" / "after_sale_policy.yaml").read_text(encoding="utf-8") + "\n# changed\n",
            encoding="utf-8",
        )
        try:
            archive_policy(tampered, archive_dir=archive_dir, dry_run=False)
            raise AssertionError("同版本不同内容应拒绝归档")
        except PolicyConfigError:
            pass

        # 发布 dry-run：不重建索引、不改归档；输出灰度/回滚指引
        release_report = Path(td) / "release.json"
        proc = subprocess.run(
            [sys.executable, str(ROOT / "scripts" / "policy_release.py"),
             "--java-root", str(real), "--dry-run", "--json-report", str(release_report)],
            cwd=str(ROOT), capture_output=True, text=True, encoding="utf-8", errors="replace",
        )
        assert proc.returncode == 0, proc.stdout + proc.stderr
        released = json.loads(release_report.read_text(encoding="utf-8"))
        assert released["dry_run"] is True
        assert released["gate"]["ok"] and released["next_steps"]
        assert released["gate"]["rule_alignment"]["ok"]
        assert released["steps"]["gate"]["ok"]
        joined = " ".join(released["next_steps"])
        assert "灰度" in joined and "回滚" in joined, released["next_steps"]

        # RAG 重建回执：必须绑定 policy_version + 政策 SHA-256 + 完整条款行数
        policy = get_policy()
        policy_path = ROOT / "app" / "policies" / "after_sale_policy.yaml"
        expected_rows = len(policy_rag.clause_documents(policy))
        receipt_path = Path(td) / "policy_index_receipt.json"
        receipt = write_index_receipt(policy, policy_path, rows=expected_rows, receipt_path=receipt_path)
        assert receipt["policy_version"] == policy.policy_version and receipt["rows"] == expected_rows
        receipt_check = verify_index_receipt(policy, policy_path, receipt_path=receipt_path)
        assert receipt_check["ok"] is True, receipt_check
        tampered_receipt = dict(receipt, rows=expected_rows + 1)
        receipt_path.write_text(json.dumps(tampered_receipt, ensure_ascii=False), encoding="utf-8")
        bad_receipt = verify_index_receipt(policy, policy_path, receipt_path=receipt_path)
        assert bad_receipt["ok"] is False and any("rows" in m for m in bad_receipt["mismatches"]), bad_receipt

        # 发布必须通过 RAG 重建/校验：校验失败不得归档、不得写 manifest
        release_archive_dir = Path(td) / "release_archive"
        manifest_path = Path(td) / "policy_release_manifest.json"
        real_verify_release = pg.verify_release_index
        real_build_index = pg.build_policy_index
        try:
            pg.verify_release_index = lambda policy_file=None: {
                "ok": False, "phase": "receipt",
                "receipt": {"ok": False, "receipt_path": str(receipt_path), "mismatches": ["missing"]},
                "live_index": {"ok": False, "reason": "not run"},
            }
            failed = release_policy(
                policy_path, java_root=real, archive_dir=release_archive_dir,
                manifest_path=manifest_path, build_index=False,
            )
            assert failed["ok"] is False and failed["released"] is False
            assert not manifest_path.exists() and not release_archive_dir.exists(), failed
            assert "拒绝发布" in (failed.get("error") or "")

            pg.verify_release_index = lambda policy_file=None: {
                "ok": True, "phase": "ok",
                "receipt": {"ok": True, "receipt": receipt, "receipt_path": str(receipt_path), "mismatches": []},
                "live_index": {"ok": True, "policy_version": policy.policy_version,
                               "expected_rows": expected_rows, "actual_rows": expected_rows},
            }
            ok_release = release_policy(
                policy_path, java_root=real, archive_dir=release_archive_dir,
                manifest_path=manifest_path, build_index=False,
            )
            assert ok_release["ok"] is True and ok_release["released"] is True, ok_release
            assert manifest_path.is_file()
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
            assert manifest["policy_version"] == policy.policy_version
            assert manifest["policy_sha256"] == policy_file_sha256(policy_path)
            assert manifest["index_verification"]["ok"] is True
            assert manifest["gate"]["rule_alignment_ok"] is True
            assert Path(ok_release["archive"]["path"]).is_file()
        finally:
            pg.verify_release_index = real_verify_release
            pg.build_policy_index = real_build_index

    # 单仓 CI workflow 必须显式接入 gate（gate 内部子进程调用 scripts/eval_after_sale_policy.py）
    workflow = (ROOT.parent / ".github" / "workflows" / "policy-governance.yml").resolve()
    assert workflow.is_file(), workflow
    text = workflow.read_text(encoding="utf-8")
    assert "ci_policy_gate.py" in text, workflow
    assert "eval_after_sale_policy.py" in text, "workflow 注释应说明 gate 调用回归 CLI"
    print("OK CI 门禁：版本同步 + 冲突 + 回归 CLI 子进程；归档幂等；发布 dry-run 指引")


def check_docs_and_workflow_yaml_checks():
    wf = ROOT.parent / ".github" / "workflows" / "policy-governance.yml"
    data = yaml.safe_load(wf.read_text(encoding="utf-8"))
    assert data["jobs"]["policy-governance"]["steps"]
    text = wf.read_text(encoding="utf-8")
    assert "scripts/ci_policy_gate.py" in text and "eval_after_sale_policy.py" in text
    # gate 命令行帮助可运行
    proc = subprocess.run(
        [sys.executable, str(ROOT / "scripts" / "policy_release.py"), "--help"],
        cwd=str(ROOT), capture_output=True, text=True, encoding="utf-8", errors="replace",
    )
    assert proc.returncode == 0 and "灰度" in proc.stdout
    print("OK CI workflow YAML 可解析；policy_release --help 含灰度说明")


def main():
    check_version_sync_checks()
    check_conflict_analysis_checks()
    check_ci_gate_and_release_checks()
    check_docs_and_workflow_yaml_checks()
    print("政策治理自检全部通过")


if __name__ == "__main__":
    main()
