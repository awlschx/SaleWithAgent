# -*- coding: utf-8 -*-
"""政策版本同步、CI 门禁与发布治理（可被 scripts/* 与测试复用）。

设计目标：
- 版本一致性：Python 政策 YAML policy_version == Java application.yaml 默认值 == Java Service @Value 默认值；
- 规则对齐：Python 政策规则（id/title/priority/when/decision/reason_code/message）必须逐条匹配
  Java 元数据 src/main/resources/after-sale/after-sale-rules.json；
- 回归评测：CI 必须调用 scripts/eval_after_sale_policy.py（本模块通过子进程调用，保证和本地命令完全一致）；
- 冲突/遮蔽：复用 app.policy_analysis 的静态覆盖分析，shadowed/unreachable/同优先级重叠属于硬失败；
- 发布：scripts/policy_release.py 按“版本/元数据/冲突/回归门禁 → 重建并校验 RAG 索引 → 归档 → manifest”执行；
  未完成对应 policy_version + policy_hash 的 RAG 重建和索引校验时拒绝发布。
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path

import yaml

from app.after_sale_rules import PolicyConfigError, PolicyDocument, load_policy, policy_path
from app.after_sale_policy_eval import POLICY_ROOT, PolicyEvalError
from app.policy_analysis import analyze_policy_conflicts

ROOT = Path(__file__).resolve().parent.parent
JAVA_METADATA_RELATIVE = Path("src/main/resources/after-sale/after-sale-rules.json")
DEFAULT_INDEX_RECEIPT_PATH = ROOT / "data" / "policy_index_receipt.json"
DEFAULT_RELEASE_MANIFEST_PATH = ROOT / "data" / "policy_release_manifest.json"


def _index_receipt_path(path: str | Path | None = None) -> Path:
    if path is not None:
        return Path(path).expanduser().resolve()
    raw = os.environ.get("POLICY_INDEX_RECEIPT_PATH", "").strip()
    return Path(raw).expanduser().resolve() if raw else DEFAULT_INDEX_RECEIPT_PATH


def _release_manifest_path(path: str | Path | None = None) -> Path:
    if path is not None:
        return Path(path).expanduser().resolve()
    raw = os.environ.get("POLICY_RELEASE_MANIFEST_PATH", "").strip()
    return Path(raw).expanduser().resolve() if raw else DEFAULT_RELEASE_MANIFEST_PATH


def _now_iso() -> str:
    return datetime.now(timezone.utc).isoformat()


def _atomic_write_json(path: Path, payload: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp, path)


def resolve_java_root(java_root: str | Path | None = None) -> Path:
    """定位 Java 仓库根（含 src/main/resources/application.yaml）。"""
    candidates: list[Path] = []
    if java_root:
        candidates.append(Path(java_root).expanduser())
    for env_name in ("JAVA_REPO_ROOT", "JAVA_SERVICE_ROOT"):
        if os.getenv(env_name):
            candidates.append(Path(os.getenv(env_name) or "").expanduser())
    here = Path(__file__).resolve()
    candidates.extend([
        ROOT.parent,
        Path.cwd().parent / "SalesWithAgent" / "SalesWIthAgent",
        here.parent.parent.parent / "SalesWithAgent" / "SalesWIthAgent",
        Path("C:/SalesWithAgent/SalesWIthAgent"),
    ])
    for candidate in candidates:
        try:
            resolved = candidate.resolve()
        except OSError:
            continue
        if (resolved / "src" / "main" / "resources" / "application.yaml").is_file():
            return resolved
    raise FileNotFoundError(
        "未找到 Java 仓库（需包含 src/main/resources/application.yaml）；"
        "请传 --java-root 或设置环境变量 JAVA_REPO_ROOT"
    )


def _placeholder_default(value) -> str | None:
    """解析 ${ENV:default} / 直接字面量；没有默认值的占位符返回 None（CI 无法静态对齐）。"""
    if not isinstance(value, str):
        return None
    text = value.strip()
    if text.startswith("${") and text.endswith("}"):
        body = text[2:-1]
        if ":" not in body:
            return None
        return body.split(":", 1)[1].strip()
    return text or None


def read_java_application_policy_version(java_root: str | Path | None = None) -> tuple[str | None, Path]:
    root = resolve_java_root(java_root)
    path = root / "src" / "main" / "resources" / "application.yaml"
    try:
        data = yaml.safe_load(path.read_text(encoding="utf-8"))
    except (OSError, yaml.YAMLError) as e:
        raise PolicyConfigError(f"无法读取 Java application.yaml: {path}: {e}") from e
    try:
        raw = data["app"]["after-sale"]["policy-version"]
    except (KeyError, TypeError) as e:
        raise PolicyConfigError(f"Java application.yaml 缺少 app.after-sale.policy-version: {path}") from e
    return _placeholder_default(raw), path


def read_java_service_default_policy_version(java_root: str | Path | None = None) -> tuple[str | None, Path]:
    root = resolve_java_root(java_root)
    path = root / "src" / "main" / "java" / "com" / "chx" / "saleswithagent" / "Service" / "Impl" / "AfterSaleServiceImpl.java"
    try:
        text = path.read_text(encoding="utf-8")
    except OSError as e:
        raise PolicyConfigError(f"无法读取 {path}: {e}") from e
    match = re.search(r"app\.after-sale\.policy-version:([A-Za-z0-9._-]+)", text)
    return (match.group(1) if match else None), path


def check_version_sync(*, policy_file: str | Path | None = None,
                       java_root: str | Path | None = None) -> dict:
    """校验 Python YAML 与 Java 两处默认版本一致；返回结构化报告（不直接 sys.exit）。"""
    policy = load_policy(policy_file)
    py_version = policy.policy_version
    app_version, app_path = read_java_application_policy_version(java_root)
    svc_version, svc_path = read_java_service_default_policy_version(java_root)
    checks = {
        "python_yaml": py_version,
        "java_application_yaml": app_version,
        "java_service_default": svc_version,
        "java_application_path": str(app_path),
        "java_service_path": str(svc_path),
        "python_policy_path": str(Path(policy_file).resolve() if policy_file else policy_path().resolve()),
    }
    ok = bool(py_version) and py_version == app_version == svc_version
    mismatches: list[str] = []
    if not ok:
        if app_version != py_version:
            mismatches.append(f"Java application.yaml 默认版本 {app_version!r} != Python policy_version {py_version!r}")
        if svc_version != py_version:
            mismatches.append(f"Java AfterSaleServiceImpl @Value 默认版本 {svc_version!r} != Python policy_version {py_version!r}")
        if app_version is None:
            mismatches.append("Java application.yaml 的 policy-version 没有静态默认值（CI 无法校验）")
        if svc_version is None:
            mismatches.append("Java AfterSaleServiceImpl 中未找到 @Value 默认 policy-version")
    return {"ok": ok, "checks": checks, "mismatches": mismatches}


def read_java_policy_metadata(java_root: str | Path | None = None) -> tuple[dict, Path]:
    """读取 Java 售后规则元数据（与 Python 政策 YAML 逐条对齐的机器可读事实源）。"""
    root = resolve_java_root(java_root)
    path = root / JAVA_METADATA_RELATIVE
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except OSError as e:
        raise PolicyConfigError(f"无法读取 Java 售后规则元数据 {path}: {e}") from e
    except json.JSONDecodeError as e:
        raise PolicyConfigError(f"Java 售后规则元数据 JSON 解析失败 {path}: {e}") from e
    if not isinstance(data, dict) or not isinstance(data.get("rules"), list):
        raise PolicyConfigError(f"Java 售后规则元数据格式非法: {path}")
    return data, path


def _condition_dump(rule) -> dict:
    return rule.when.model_dump(by_alias=True, exclude_none=True)


def check_rule_metadata_alignment(*, policy_file: str | Path | None = None,
                                  java_root: str | Path | None = None) -> dict:
    """校验 Python 政策 YAML 与 Java 规则元数据逐条一致。

    对齐字段：policy_id/policy_version/timezone、defaults.decision/reason_code/message，
    以及每条规则的 id/title/priority/enabled/when/decision/reason_code/message。
    citation/guidance 属于语言解释层，允许 Java 元数据不重复保存；其余决策语义必须一致。
    """
    policy = load_policy(policy_file)
    java_meta, metadata_path = read_java_policy_metadata(java_root)
    mismatches: list[str] = []
    for field, py_val, java_val in (
        ("policy_id", policy.policy_id, java_meta.get("policy_id")),
        ("policy_version", policy.policy_version, java_meta.get("policy_version")),
        ("timezone", policy.timezone, java_meta.get("timezone")),
    ):
        if py_val != java_val:
            mismatches.append(f"{field}: Python={py_val!r} JavaMetadata={java_val!r}")
    java_defaults = java_meta.get("defaults") if isinstance(java_meta.get("defaults"), dict) else {}
    for field in ("decision", "reason_code", "message"):
        py_val = getattr(policy.defaults, field)
        if py_val != java_defaults.get(field):
            mismatches.append(
                f"defaults.{field}: Python={py_val!r} JavaMetadata={java_defaults.get(field)!r}"
            )
    py_rules = {r.id: r for r in policy.rules}
    java_rules: dict[str, dict] = {}
    for raw in java_meta.get("rules") or []:
        rid = str(raw.get("id") or "")
        if not rid or rid in java_rules:
            mismatches.append(f"Java 元数据规则 id 为空或重复: {rid!r}")
            continue
        java_rules[rid] = raw
    missing_in_python = sorted(set(java_rules) - set(py_rules))
    missing_in_java = sorted(set(py_rules) - set(java_rules))
    if missing_in_python:
        mismatches.append(f"Python 政策缺少 Java 元数据规则: {missing_in_python}")
    if missing_in_java:
        mismatches.append(f"Java 元数据缺少 Python 政策规则: {missing_in_java}")
    for rid in sorted(set(py_rules) & set(java_rules)):
        py_rule = py_rules[rid]
        java_rule = java_rules[rid]
        checks = [
            ("title", py_rule.title, java_rule.get("title")),
            ("priority", py_rule.priority, java_rule.get("priority")),
            ("enabled", py_rule.enabled, bool(java_rule.get("enabled", True))),
            ("when", _condition_dump(py_rule), java_rule.get("when")),
            ("decision", py_rule.decision, java_rule.get("decision")),
            ("reason_code", py_rule.reason_code, java_rule.get("reason_code")),
            ("message", py_rule.message, java_rule.get("message")),
        ]
        for field, py_val, java_val in checks:
            if py_val != java_val:
                mismatches.append(
                    f"规则 {rid}.{field}: Python={py_val!r} JavaMetadata={java_val!r}"
                )
    checks_out = {
        "metadata_path": str(metadata_path),
        "python_rule_count": len(py_rules),
        "java_rule_count": len(java_rules),
        "missing_in_python": missing_in_python,
        "missing_in_java": missing_in_java,
        "policy_version": policy.policy_version,
    }
    return {"ok": not mismatches, "checks": checks_out, "mismatches": mismatches}


def _eval_policy_relative(policy_file: str | Path | None) -> str | None:
    """eval_after_sale_policy.py 的 --policy 只接受 app/policies 下的相对路径。"""
    if policy_file is None:
        return None
    p = Path(policy_file).resolve()
    base = POLICY_ROOT.resolve()
    if p != base and base not in p.parents:
        raise PolicyEvalError(f"政策文件必须位于 {base} 之下才能用于回归评测: {policy_file}")
    return p.relative_to(base).as_posix()


def _run_eval_cli(*, policy_file: str | Path | None = None,
                  cases_path: str | Path | None = None,
                  json_report: str | Path | None = None) -> dict:
    script = ROOT / "scripts" / "eval_after_sale_policy.py"
    cmd = [sys.executable, str(script)]
    if cases_path:
        cmd += ["--cases", str(cases_path)]
    rel = _eval_policy_relative(policy_file)
    if rel:
        cmd += ["--policy", rel]
    if json_report:
        cmd += ["--json-report", str(json_report)]
    env = dict(os.environ)
    env.setdefault("PYTHONIOENCODING", "utf-8")
    env.setdefault("PYTHONUTF8", "1")
    proc = subprocess.run(
        cmd, cwd=str(ROOT), env=env, capture_output=True, text=True,
        encoding="utf-8", errors="replace",
    )
    return {
        "command": cmd,
        "returncode": proc.returncode,
        "stdout": proc.stdout,
        "stderr": proc.stderr,
        "ok": proc.returncode == 0,
    }


def run_ci_gate(*, java_root: str | Path | None = None,
                policy_file: str | Path | None = None,
                cases_path: str | Path | None = None,
                eval_report: str | Path | None = None) -> dict:
    """执行 CI 政策治理门禁：版本同步 + 规则冲突分析 + 回归评测子进程，返回汇总报告。"""
    try:
        version = check_version_sync(policy_file=policy_file, java_root=java_root)
    except (PolicyConfigError, FileNotFoundError) as e:
        return {
            "ok": False, "error": str(e),
            "version_sync": None, "conflicts": None, "regression": None,
        }
    policy = load_policy(policy_file)
    try:
        rule_alignment = check_rule_metadata_alignment(policy_file=policy_file, java_root=java_root)
    except PolicyConfigError as e:
        rule_alignment = {"ok": False, "checks": None, "mismatches": [str(e)], "error": str(e)}
    conflicts = analyze_policy_conflicts(policy)
    regression = _run_eval_cli(
        policy_file=policy_file, cases_path=cases_path, json_report=eval_report,
    )
    ok = bool(version["ok"] and rule_alignment["ok"] and conflicts["ok"] and regression["ok"])
    return {
        "ok": ok,
        "version_sync": version,
        "rule_alignment": rule_alignment,
        "conflicts": conflicts,
        "regression": regression,
        "policy_version": policy.policy_version,
        "java_root": str(resolve_java_root(java_root)),
    }


def archive_policy(policy_file: str | Path, *, archive_dir: str | Path | None = None,
                   dry_run: bool = False) -> dict:
    """发布时把已校验政策复制为不可变归档快照 app/policies/archive/after_sale_policy_<version>.yaml。"""
    p = Path(policy_file).resolve()
    base = POLICY_ROOT.resolve()
    if p != base and base not in p.parents:
        raise PolicyConfigError(f"待归档政策必须位于 {base} 之下: {policy_file}")
    policy = load_policy(p)
    target_dir = Path(archive_dir) if archive_dir else base / "archive"
    target = target_dir / f"after_sale_policy_{policy.policy_version}.yaml"
    existed = target.exists()
    if existed:
        same = target.read_bytes() == p.read_bytes()
        if not same:
            raise PolicyConfigError(
                f"归档文件已存在且内容不同，请先确认是否已发布过版本 {policy.policy_version}: {target}"
            )
        return {"archived": False, "already_exists": True, "path": str(target),
                "policy_version": policy.policy_version}
    if dry_run:
        return {"archived": False, "would_archive": True, "path": str(target),
                "policy_version": policy.policy_version}
    target_dir.mkdir(parents=True, exist_ok=True)
    target.write_bytes(p.read_bytes())
    return {"archived": True, "already_exists": False, "path": str(target),
            "policy_version": policy.policy_version}


def build_policy_index(policy_file: str | Path | None = None, *, dry_run: bool = False) -> dict:
    """调用 app.create_policy_milvus 重建当前政策索引（要求 Milvus Lite 锁已释放）。"""
    if dry_run:
        return {"executed": False, "dry_run": True,
                "reason": "dry-run 不写 Milvus；正式执行前需停止占用 data/milvus.db 的 Python 服务",
                "command": [sys.executable, "-m", "app.create_policy_milvus"]}
    env = dict(os.environ)
    env.setdefault("PYTHONIOENCODING", "utf-8")
    env.setdefault("PYTHONUTF8", "1")
    if policy_file is not None:
        env["AFTER_SALE_POLICY_FILE"] = str(Path(policy_file).resolve())
    proc = subprocess.run(
        [sys.executable, "-m", "app.create_policy_milvus"],
        cwd=str(ROOT), env=env, capture_output=True, text=True,
        encoding="utf-8", errors="replace",
    )
    return {
        "executed": True,
        "ok": proc.returncode == 0,
        "returncode": proc.returncode,
        "stdout": proc.stdout,
        "stderr": proc.stderr,
    }


def policy_file_sha256(policy_file: str | Path | None = None) -> str:
    p = Path(policy_file).expanduser().resolve() if policy_file else policy_path().resolve()
    try:
        return hashlib.sha256(p.read_bytes()).hexdigest()
    except OSError as e:
        raise PolicyConfigError(f"无法读取政策文件 {p}: {e}") from e


def _expected_rule_ids(policy: PolicyDocument) -> list[str]:
    return [r.id for r in policy.rules if r.enabled] + ["DEFAULT"]


def write_index_receipt(policy: PolicyDocument,
                        policy_file: str | Path | None,
                        *,
                        rows: int,
                        collection: str = "policies",
                        receipt_path: str | Path | None = None) -> dict:
    """RAG 重建成功后写入索引回执：绑定 policy_version + 政策文件 SHA-256 + 条款行数。"""
    p = Path(policy_file).expanduser().resolve() if policy_file else policy_path().resolve()
    target = _index_receipt_path(receipt_path)
    receipt = {
        "schema_version": 1,
        "policy_id": policy.policy_id,
        "policy_version": policy.policy_version,
        "policy_sha256": policy_file_sha256(p),
        "policy_file": str(p),
        "rows": int(rows),
        "rule_ids": _expected_rule_ids(policy),
        "collection": collection,
        "embed_dim": 1024,
        "built_at": _now_iso(),
    }
    _atomic_write_json(target, receipt)
    return receipt


def read_index_receipt(receipt_path: str | Path | None = None) -> tuple[dict | None, Path]:
    target = _index_receipt_path(receipt_path)
    if not target.is_file():
        return None, target
    try:
        data = json.loads(target.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return None, target
    return (data if isinstance(data, dict) else None), target


def verify_index_receipt(policy: PolicyDocument,
                         policy_file: str | Path | None = None,
                         *,
                         receipt_path: str | Path | None = None) -> dict:
    """校验 RAG 重建回执与当前政策版本/文件内容/条款集合完全绑定。"""
    receipt, target = read_index_receipt(receipt_path)
    mismatches: list[str] = []
    if receipt is None:
        mismatches.append(f"缺少 RAG 索引重建回执: {target}")
        return {"ok": False, "receipt_path": str(target), "receipt": None, "mismatches": mismatches}
    expected_sha = policy_file_sha256(policy_file)
    expected_ids = _expected_rule_ids(policy)
    for field, want, got in (
        ("policy_id", policy.policy_id, receipt.get("policy_id")),
        ("policy_version", policy.policy_version, receipt.get("policy_version")),
        ("policy_sha256", expected_sha, receipt.get("policy_sha256")),
        ("rows", len(expected_ids), receipt.get("rows")),
        ("rule_ids", expected_ids, receipt.get("rule_ids")),
    ):
        if want != got:
            mismatches.append(f"回执 {field} 不匹配: expected={want!r} got={got!r}")
    return {
        "ok": not mismatches,
        "receipt_path": str(target),
        "receipt": receipt,
        "mismatches": mismatches,
    }


def verify_release_index(policy_file: str | Path | None = None) -> dict:
    """发布前校验：重建回执 + 在线 RAG 集合都包含当前 policy_version 的完整条款。"""
    policy = load_policy(policy_file)
    receipt_check = verify_index_receipt(policy, policy_file)
    live: dict
    if not receipt_check["ok"]:
        live = {"ok": False, "reason": "未通过 RAG 重建回执校验，跳过在线索引校验"}
    else:
        try:
            from app.policy_rag import verify_policy_index
            live = verify_policy_index(policy)
        except Exception as e:  # noqa: BLE001
            live = {"ok": False, "reason": f"{type(e).__name__}: {e}"}
    return {
        "ok": bool(receipt_check["ok"] and live.get("ok")),
        "phase": "ok" if receipt_check["ok"] and live.get("ok") else ("receipt" if not receipt_check["ok"] else "live_index"),
        "receipt": receipt_check,
        "live_index": live,
    }


def write_release_manifest(policy: PolicyDocument,
                           policy_file: str | Path | None,
                           *,
                           index_verification: dict,
                           gate: dict,
                           archived: dict | None,
                           manifest_path: str | Path | None = None) -> dict:
    """写发布 manifest：把 policy_version/政策哈希/索引回执/门禁结果绑定为一条发布记录。"""
    target = _release_manifest_path(manifest_path)
    p = Path(policy_file).expanduser().resolve() if policy_file else policy_path().resolve()
    manifest = {
        "schema_version": 1,
        "policy_id": policy.policy_id,
        "policy_version": policy.policy_version,
        "policy_sha256": policy_file_sha256(p),
        "policy_file": str(p),
        "rule_ids": _expected_rule_ids(policy),
        "released_at": _now_iso(),
        "gate": {
            "ok": bool(gate.get("ok")),
            "version_sync_ok": bool((gate.get("version_sync") or {}).get("ok")),
            "rule_alignment_ok": bool((gate.get("rule_alignment") or {}).get("ok")),
            "conflicts_ok": bool((gate.get("conflicts") or {}).get("ok")),
            "regression_ok": bool((gate.get("regression") or {}).get("ok")),
        },
        "index_verification": {
            "ok": bool(index_verification.get("ok")),
            "receipt": (index_verification.get("receipt") or {}).get("receipt"),
            "receipt_path": (index_verification.get("receipt") or {}).get("receipt_path"),
            "live_index": index_verification.get("live_index"),
        },
        "archived_policy": archived,
    }
    _atomic_write_json(target, manifest)
    return {"path": str(target), "manifest": manifest}


def release_policy(policy_file: str | Path | None = None,
                   *,
                   java_root: str | Path | None = None,
                   cases_path: str | Path | None = None,
                   dry_run: bool = False,
                   build_index: bool = False,
                   no_archive: bool = False,
                   archive_dir: str | Path | None = None,
                   manifest_path: str | Path | None = None,
                   eval_report: str | Path | None = None) -> dict:
    """政策发布流水线：门禁 →（重建）RAG 索引并校验 → 归档 → 写入发布 manifest。

    关键约束：未通过 gate、未绑定当前政策哈希的 RAG 重建回执、在线索引校验失败时，
    绝不归档/写发布 manifest；--dry-run 仅输出计划。
    """
    policy = load_policy(policy_file)
    report: dict = {
        "ok": False,
        "released": False,
        "dry_run": dry_run,
        "policy_version": policy.policy_version,
        "policy_sha256": policy_file_sha256(policy_file),
        "steps": {},
        "next_steps": [
            "灰度：先用候选文件启动少量实例（AFTER_SALE_POLICY_FILE=<候选政策文件>），并确认索引包含对应 policy_version；",
            "观察：GET /metrics 与 /health/alerts 的 precheck/RAG/工具/planner/fallback 指标和告警，确认无异常后再切全量；",
            "回滚：用 app/policies/archive/ 下旧版本 YAML + 对应索引版本，重启对应实例；",
        ],
    }
    gate = run_ci_gate(
        java_root=java_root, policy_file=policy_file, cases_path=cases_path, eval_report=eval_report,
    )
    report["gate"] = gate
    report["steps"]["gate"] = {"ok": gate.get("ok")}
    if not gate.get("ok"):
        report["error"] = "CI 门禁未通过（版本/规则元数据对齐/冲突/回归）"
        return report
    if dry_run:
        report.update({
            "ok": True,
            "released": False,
            "index_plan": {
                "would_build_index": bool(build_index),
                "would_verify_receipt_and_live_index": True,
                "note": "dry-run 不归档、不重建索引、不写发布 manifest",
            },
        })
        return report

    if build_index:
        index_build = build_policy_index(policy_file, dry_run=False)
        report["steps"]["index_build"] = index_build
        report["index_build"] = index_build
        if not index_build.get("ok"):
            report["error"] = "RAG 索引重建失败，拒绝发布"
            return report
    else:
        report["steps"]["index_build"] = {"executed": False,
                                          "reason": "未传 --build-index，将校验已有 RAG 重建回执与在线索引"}

    index_verification = verify_release_index(policy_file)
    report["index_verification"] = index_verification
    report["index"] = index_verification
    report["steps"]["index_verification"] = {"ok": index_verification.get("ok"),
                                             "phase": index_verification.get("phase")}
    if not index_verification.get("ok"):
        report["error"] = (
            "RAG 索引未完成重建/校验，拒绝发布：需执行 python scripts/policy_release.py --build-index "
            "并确保索引包含当前 policy_version 与完整条款"
        )
        return report

    archived = None
    if not no_archive:
        try:
            archived = archive_policy(policy_file, archive_dir=archive_dir, dry_run=False)
        except Exception as e:  # noqa: BLE001
            report["error"] = f"政策归档失败: {e}"
            report["steps"]["archive"] = {"error": str(e)}
            return report
    report["archive"] = archived
    report["steps"]["archive"] = archived or {"skipped": True}

    manifest = write_release_manifest(
        policy, policy_file,
        index_verification=index_verification, gate=gate,
        archived=archived, manifest_path=manifest_path,
    )
    report["manifest"] = manifest
    report["steps"]["manifest"] = {"ok": True, "path": manifest["path"]}
    report.update({"ok": True, "released": True})
    return report


def default_policy_file() -> Path:
    try:
        return policy_path()
    except Exception:
        return POLICY_ROOT / "after_sale_policy.yaml"
