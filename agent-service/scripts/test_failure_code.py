# -*- coding: utf-8 -*-
"""graph1.failure_code 自检：枚举、文案、violation 归并、异常分类。

    python scripts/test_failure_code.py
"""
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from app.graph1.failure_code import (  # noqa: E402
    DEFAULT_FALLBACK_MESSAGE,
    FALLBACK_MESSAGES,
    FailureCode,
    VIOLATION_TO_FAILURE_CODE,
    coerce_failure_code,
    failure_code_from_exception,
    failure_code_from_violation,
    failure_code_from_violations,
    fallback_message,
    is_timeout_exception,
)


def check_enum():
    expected = {
        "fabrication", "after_sale_answer_invalid", "ui_action_answer_invalid",
        "constraint_unsatisfied", "empty_result", "tool_error", "timeout", "planner_invalid",
        "parser_invalid", "upstream_error", "max_rounds", "internal_error",
    }
    assert {c.value for c in FailureCode} == expected, {c.value for c in FailureCode}
    assert len(FailureCode) == len(expected)
    assert str(FailureCode.TIMEOUT) == "timeout"
    # str Enum：JSON 可序列化、可与字符串比较
    assert FailureCode.TOOL_ERROR == "tool_error"
    assert json.loads(json.dumps({"failure_code": FailureCode.TIMEOUT.value})) == {"failure_code": "timeout"}
    print("OK FailureCode 枚举：值唯一、str 可序列化")


def check_coerce_and_messages():
    assert coerce_failure_code(None) is None
    assert coerce_failure_code(FailureCode.FABRICATION) is FailureCode.FABRICATION
    assert coerce_failure_code(" timeout ") is FailureCode.TIMEOUT
    assert coerce_failure_code("not_a_code") is None

    # 所有枚举都有非空兜底文案
    for code in FailureCode:
        msg = fallback_message(code)
        assert isinstance(msg, str) and msg.strip(), code
        assert msg == FALLBACK_MESSAGES[code]
    assert fallback_message("unknown") == DEFAULT_FALLBACK_MESSAGE
    assert fallback_message(None) == DEFAULT_FALLBACK_MESSAGE
    assert fallback_message("constraint_unsatisfied") == FALLBACK_MESSAGES[FailureCode.CONSTRAINT_UNSATISFIED]
    assert failure_code_from_violation("needs_clarification") is None
    print("OK 归一化 + 每个失败码都有兜底文案")


def check_violation_mapping():
    cases = [
        ("unknown_id:1203", FailureCode.FABRICATION),
        ("price_mismatch:1347", FailureCode.FABRICATION),
        ("ungrounded_price_list", FailureCode.FABRICATION),
    ("after_sale_answer_invalid:unknown_rule_id:AS-999", FailureCode.AFTER_SALE_ANSWER_INVALID),
    ("ui_action_answer_invalid:completed_claim", FailureCode.UI_ACTION_ANSWER_INVALID),
        ({"code": "constraint_unsatisfied", "detail": "price > max"}, FailureCode.CONSTRAINT_UNSATISFIED),
        ("empty_result", FailureCode.EMPTY_RESULT),
        ("tool_error", FailureCode.TOOL_ERROR),
        ("budget_exhausted", FailureCode.TIMEOUT),
        ("planner_invalid", FailureCode.PLANNER_INVALID),
        ("parser_invalid", FailureCode.PARSER_INVALID),
        ("max_rounds", FailureCode.MAX_ROUNDS),
        ("upstream_error", FailureCode.UPSTREAM_ERROR),
        ("internal_error", FailureCode.INTERNAL_ERROR),
        (FailureCode.TOOL_ERROR, FailureCode.TOOL_ERROR),
        ({"code": None}, None),
        ("weird_code", None),
        (None, None),
    ]
    for violation, expected in cases:
        got = failure_code_from_violation(violation)
        assert got is expected, (violation, got, expected)

    assert failure_code_from_violations([]) is None
    assert failure_code_from_violations([], default=FailureCode.INTERNAL_ERROR) is FailureCode.INTERNAL_ERROR
    # 多个 violation 按优先级：TOOL_ERROR > FABRICATION > CONSTRAINT > EMPTY
    mixed = [{"code": "empty_result"}, {"code": "constraint_unsatisfied"}, {"code": "tool_error"}]
    assert failure_code_from_violations(mixed) is FailureCode.TOOL_ERROR
    assert failure_code_from_violations(["empty_result", "constraint_unsatisfied"]) is FailureCode.CONSTRAINT_UNSATISFIED
    assert failure_code_from_violations(["unknown_id:1", "constraint_unsatisfied"]) is FailureCode.FABRICATION
    assert failure_code_from_violations(("needs_clarification", "weird")) is None
    # 生成器/迭代器也能消费
    assert failure_code_from_violations(v for v in ["parser_invalid"]) is FailureCode.PARSER_INVALID
    assert all(v is not None for v in VIOLATION_TO_FAILURE_CODE.values())
    print("OK violation → failure_code 映射与多 violation 优先级")


def check_exception_mapping():
    assert is_timeout_exception(TimeoutError("t")) is True
    assert is_timeout_exception(ValueError("x")) is False

    class APITimeoutError(Exception):
        pass

    try:
        try:
            raise APITimeoutError("inner timeout")
        except Exception as inner:
            raise RuntimeError("wrapped") from inner
    except Exception as e:
        assert is_timeout_exception(e) is True
        assert failure_code_from_exception(e) is FailureCode.TIMEOUT

    assert failure_code_from_exception(ValueError("boom")) is FailureCode.UPSTREAM_ERROR
    print("OK 异常分类：超时（含包装）→ TIMEOUT，其余 → UPSTREAM_ERROR")


if __name__ == "__main__":
    check_enum()
    check_coerce_and_messages()
    check_violation_mapping()
    check_exception_mapping()
    print("failure_code 自检全部通过")
