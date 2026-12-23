# -*- coding: utf-8 -*-
"""售后政策回归评测器（Policy Regression）。

定位：
- 读取版本化金标集（app/policies/eval/after_sale_policy_cases.yaml），批量回放
  “订单事实 → 期望 decision/reason_code/matched_rule_id/...”，用于改 YAML 前发现行为漂移；
- 只调用确定性规则引擎（after_sale_rules），不调用 LLM / embedding / Milvus / Java HTTP；
- 支持按 case 指定历史归档政策文件，回放政策版本切换与生效窗口行为；
- 输出可读汇总 + 可选 JSON 报告，CLI 退出码 0/1 便于接 CI。

边界：
- 订单级政策规则由本评测覆盖；多次部分售后、累计数量、金额等业务约束由 Java 权威实现，
  回归在 Java AfterSaleServiceIntegrationTest（不在本评测器内模拟）。
"""
from __future__ import annotations

from datetime import datetime
from pathlib import Path
from typing import Literal

import yaml
from pydantic import BaseModel, ConfigDict, Field, ValidationError, model_validator

from app.after_sale_rules import build_facts, evaluate_policy, load_policy

POLICY_ROOT = Path(__file__).resolve().parent / "policies"
DEFAULT_POLICY_FILE = "after_sale_policy.yaml"
DEFAULT_CASES_PATH = POLICY_ROOT / "eval" / "after_sale_policy_cases.yaml"


class PolicyEvalError(RuntimeError):
    """金标集文件缺失/格式错误/政策文件越界等评测配置问题。"""


class EvalExpected(BaseModel):
    """单条 case 的期望结果。只比较显式填写的字段。"""

    model_config = ConfigDict(extra="forbid")

    decision: Literal["eligible", "ineligible", "need_info", "manual_review"]
    reason_code: str
    matched_rule_id: str | None
    policy_version: str | None = None
    message: str | None = None
    message_contains: str | None = None
    missing_info: list[str] | None = None


class PolicyEvalCase(BaseModel):
    model_config = ConfigDict(extra="forbid")

    id: str = Field(pattern=r"^[A-Za-z0-9._-]{1,100}$")
    category: str = Field(min_length=1, max_length=64)
    description: str = ""
    policy_file: str | None = None
    now: datetime
    order: dict
    after_sale_type: str
    expected: EvalExpected | None = None
    expected_error: str | None = None

    @model_validator(mode="after")
    def _one_expectation(self) -> "PolicyEvalCase":
        if (self.expected is None) == (self.expected_error is None):
            raise ValueError("expected 与 expected_error 必须且只能填写一个")
        return self


class PolicyEvalDataset(BaseModel):
    model_config = ConfigDict(extra="forbid")

    schema_version: Literal[1]
    policy_under_test: str = DEFAULT_POLICY_FILE
    notes: list[str] = Field(default_factory=list)
    cases: list[PolicyEvalCase] = Field(min_length=1)

    @model_validator(mode="after")
    def _unique_ids(self) -> "PolicyEvalDataset":
        ids = [c.id for c in self.cases]
        if len(ids) != len(set(ids)):
            dup = sorted({x for x in ids if ids.count(x) > 1})
            raise ValueError(f"case id 重复: {dup}")
        return self


class EvalCaseResult(BaseModel):
    id: str
    category: str
    description: str = ""
    passed: bool
    policy_file: str
    expected: dict
    actual: dict | None = None
    actual_error: str | None = None
    failures: list[str] = Field(default_factory=list)


class EvalReport(BaseModel):
    dataset_path: str
    policy_under_test: str
    total: int
    passed: int
    failed: int
    by_category: dict[str, dict[str, int]]
    results: list[EvalCaseResult]


def _resolve_policy_path(raw: str | None, default_file: str) -> Path:
    rel = (raw or default_file or DEFAULT_POLICY_FILE).strip()
    if not rel:
        raise PolicyEvalError("policy_file 为空")
    base = POLICY_ROOT.resolve()
    p = (base / rel).resolve()
    if p != base and base not in p.parents:
        raise PolicyEvalError(f"policy_file 必须位于 {base} 之下: {rel!r}")
    if not p.is_file():
        raise PolicyEvalError(f"政策文件不存在: {p}")
    return p


def load_dataset(path: str | Path | None = None) -> PolicyEvalDataset:
    p = Path(path).expanduser() if path is not None else DEFAULT_CASES_PATH
    try:
        raw = p.read_text(encoding="utf-8")
    except OSError as e:
        raise PolicyEvalError(f"无法读取政策回归金标集 {p}: {e}") from e
    try:
        data = yaml.safe_load(raw)
    except yaml.YAMLError as e:
        raise PolicyEvalError(f"政策回归金标集 YAML 解析失败: {e}") from e
    if not isinstance(data, dict):
        raise PolicyEvalError("政策回归金标集顶层必须是对象")
    try:
        return PolicyEvalDataset.model_validate(data)
    except ValidationError as e:
        raise PolicyEvalError(f"政策回归金标集 schema 校验失败: {e}") from e


def _compare_expected(expected: EvalExpected, actual: dict) -> list[str]:
    failures: list[str] = []
    for field in ("decision", "reason_code", "matched_rule_id"):
        exp = getattr(expected, field)
        act = actual.get(field)
        if exp != act:
            failures.append(f"{field}: expected {exp!r}, got {act!r}")
    if expected.policy_version is not None and expected.policy_version != actual.get("policy_version"):
        failures.append(
            f"policy_version: expected {expected.policy_version!r}, got {actual.get('policy_version')!r}"
        )
    if expected.message is not None and expected.message != actual.get("message"):
        failures.append(f"message: expected {expected.message!r}, got {actual.get('message')!r}")
    if expected.message_contains is not None and expected.message_contains not in str(actual.get("message") or ""):
        failures.append(
            f"message_contains: {expected.message_contains!r} not in {actual.get('message')!r}"
        )
    if expected.missing_info is not None and expected.missing_info != actual.get("missing_info"):
        failures.append(
            f"missing_info: expected {expected.missing_info!r}, got {actual.get('missing_info')!r}"
        )
    return failures


def _actual_summary(result: dict) -> dict:
    keys = (
        "policy_version", "decision", "reason_code", "matched_rule_id", "matched_rule_title",
        "pending_rule_id", "message", "citation", "guidance", "missing_fields", "missing_info",
    )
    return {k: result.get(k) for k in keys if k in result}


def _run_one(case: PolicyEvalCase, *, default_policy_file: str,
             policy_cache: dict[Path, object]) -> EvalCaseResult:
    policy_path = _resolve_policy_path(case.policy_file, default_policy_file)
    rel_policy = str(policy_path.relative_to(POLICY_ROOT.resolve())).replace("\\", "/")
    expected_dict = (
        case.expected.model_dump(exclude_none=True) if case.expected is not None
        else {"error": case.expected_error}
    )
    # 政策缓存按文件路径共享：同一版本金标批量回放只解析/校验一次
    if policy_path not in policy_cache:
        policy_cache[policy_path] = load_policy(policy_path)
    policy = policy_cache[policy_path]

    try:
        facts = build_facts(case.order, case.after_sale_type, policy, now=case.now)
        result = evaluate_policy(policy, facts, now=case.now)
    except Exception as e:
        actual_error = type(e).__name__
        if case.expected_error is None:
            return EvalCaseResult(
                id=case.id, category=case.category, description=case.description, passed=False,
                policy_file=rel_policy, expected=expected_dict, actual_error=actual_error,
                failures=[f"unexpected error {actual_error}: {e}"],
            )
        if actual_error == case.expected_error:
            return EvalCaseResult(
                id=case.id, category=case.category, description=case.description, passed=True,
                policy_file=rel_policy, expected=expected_dict, actual_error=actual_error,
            )
        return EvalCaseResult(
            id=case.id, category=case.category, description=case.description, passed=False,
            policy_file=rel_policy, expected=expected_dict, actual_error=actual_error,
            failures=[f"expected error {case.expected_error!r}, got {actual_error!r}: {e}"],
        )

    if case.expected_error is not None:
        return EvalCaseResult(
            id=case.id, category=case.category, description=case.description, passed=False,
            policy_file=rel_policy, expected=expected_dict, actual=_actual_summary(result),
            failures=[f"expected error {case.expected_error!r}, but evaluation succeeded"],
        )

    failures = _compare_expected(case.expected, result)  # type: ignore[arg-type]
    return EvalCaseResult(
        id=case.id, category=case.category, description=case.description,
        passed=not failures, policy_file=rel_policy, expected=expected_dict,
        actual=_actual_summary(result), failures=failures,
    )


def run_cases(cases: list[PolicyEvalCase], *,
              default_policy_file: str = DEFAULT_POLICY_FILE) -> EvalReport:
    policy_cache: dict[Path, object] = {}
    results = [
        _run_one(case, default_policy_file=default_policy_file, policy_cache=policy_cache)
        for case in cases
    ]
    by_category: dict[str, dict[str, int]] = {}
    for r in results:
        bucket = by_category.setdefault(r.category, {"total": 0, "passed": 0, "failed": 0})
        bucket["total"] += 1
        bucket["passed" if r.passed else "failed"] += 1
    return EvalReport(
        dataset_path="<memory>",
        policy_under_test=default_policy_file,
        total=len(results),
        passed=sum(1 for r in results if r.passed),
        failed=sum(1 for r in results if not r.passed),
        by_category=by_category,
        results=results,
    )


def run_regression(cases_path: str | Path | None = None,
                   *, policy_under_test: str | None = None) -> EvalReport:
    """回放金标集；policy_under_test 可覆盖“默认被评测政策文件”（相对 app/policies）。

    用于发布前对 draft/候选政策文件回放（不改变正式 after_sale_policy.yaml），
    用例自身显式指定的 policy_file（历史版本切换/过期夹具）仍优先。
    """
    dataset = load_dataset(cases_path)
    default_policy = (policy_under_test or dataset.policy_under_test).strip()
    report = run_cases(dataset.cases, default_policy_file=default_policy)
    report.dataset_path = str((Path(cases_path) if cases_path is not None else DEFAULT_CASES_PATH))
    report.policy_under_test = default_policy
    return report


__all__ = [
    "DEFAULT_CASES_PATH",
    "DEFAULT_POLICY_FILE",
    "POLICY_ROOT",
    "EvalCaseResult",
    "EvalExpected",
    "EvalReport",
    "PolicyEvalCase",
    "PolicyEvalDataset",
    "PolicyEvalError",
    "load_dataset",
    "run_cases",
    "run_regression",
]
