# -*- coding: utf-8 -*-
"""售后回答硬校验（确定性，基于已验证 evidence，不调用 LLM）。

背景：service_mode 下的客服回答会跳过多 Agent 的商品编造守卫；售后又涉及资格结论、
退款/物流/政策条款等高风险陈述，不能只依赖 responder prompt。本模块在 verify_answer 阶段
对最终回答做低成本、可测试的硬校验：
  1. 禁止把后端字段名/代码名原样输出给用户；
  2. 禁止未发生动作/承诺（已为您提交、已转人工、已退款到账、保证退款等）；
  3. 预检结论一致性：ineligible/need_info 不得说“符合申请条件/已审核通过”等；eligible 不得说“不符合条件”；
  4. 预检必须带“仅供参考/最终以实际提交或系统审核为准”的免责声明；
  5. need_info 必须用 missing_info 中的中文信息项（或明确要求补充）向用户提问；
  6. 回答中出现的规则编号（AS-xxx/SK-xxx）必须来自 evidence；
  7. 售后列表/详情回答中出现的售后单号（AS+数字）必须来自 evidence；
  8. 售后状态一致性：PENDING_REVIEW/APPROVED/RETURNING 不得声称已退款/已退货退款/已同意等未发生状态。
"""
from __future__ import annotations

import re

AFTER_SALE_EVIDENCE_KINDS = frozenset({
    "after_sale_precheck", "after_sale_policy", "after_sales", "after_sale_detail",
})

_BACKEND_FIELD_RE = re.compile(
    r"(?<![A-Za-z0-9_])(?:"
    r"missing_fields|missing_info|order_no|order\.status|order\.order_type|order\.receive_time|"
    r"order\.after_sale_active|order\.paid_at|request\.after_sale_type|after_sale_type|"
    r"after_sale_status|after_sale_detail|after_sale_precheck|after_sale_policy|"
    r"afterSaleStatusText|afterSaleStatus|afterSaleType|afterSaleTicketNo|afterSaleActive|"
    r"ticket_no|product_id|order_item_id|items_valid|item_error_code|item_error_message|"
    r"full_order_required|full_order_auto_selected|items_provided|apply_amount|max_refund_amount|"
    r"reference|clarification"
    r")(?![A-Za-z0-9_])",
    re.IGNORECASE,
)

_RULE_ID_RE = re.compile(r"(?<![A-Za-z0-9])((?:AS|SK)-\d{3})(?![A-Za-z0-9])")
_TICKET_NO_RE = re.compile(r"(?<![A-Za-z0-9])(AS\d{6,})(?![A-Za-z0-9])")

_FORBIDDEN_PROMISE_PATTERNS = (
    ("already_acted", re.compile(r"已为您(?:提交|登记|取消|办理|填写|申请|转人工)")),
    ("transferred_human", re.compile(r"已转人工(?:客服)?")),
    ("agreed_refund", re.compile(r"已同意退款")),
    ("refund_arrived", re.compile(r"已退款到账")),
    ("eta_promise", re.compile(r"预计[^。；;\n]{0,12}到账")),
    ("guarantee", re.compile(r"保证退款|一定能退|肯定能退|一定能申请|保证可以退")),
    ("submitted", re.compile(r"已(?:提交|申请)(?:售后|退款)")),
)

# 预检 decision != eligible 时禁止的“可申请/通过/已退款”式表述；
# 用负向回顾避免误伤“不符合申请条件/暂不可以申请”等否定句。
_POSITIVE_CLAIM_RE = re.compile(
    r"(?<!不)(?<!未)符合(?:申请|售后)?条件|已审核通过|已同意退款|已退款|"
    r"(?<!不)(?<!无法)(?<!不能)可以申请(?:退款|退货退款|售后)|"
    r"预检通过"
)
# 预检 decision == eligible 时禁止的否定式结论
_NEGATIVE_CLAIM_RE = re.compile(r"不符合(?:申请|售后)?条件|无法申请|预检不通过")
_RETURN_IN_PROGRESS_RE = re.compile(r"退货中")
_APPROVED_RE = re.compile(r"已同意|审核通过")
_REFUND_DONE_RE = re.compile(r"(?<!退货)已退款(?!金额)")
_RETURN_DONE_RE = re.compile(r"已退货退款")

_DISCLAIMER_FINAL_RE = re.compile(r"实际提交|系统审核|最终以")


def _evidence_list(evidence) -> list[dict]:
    if not isinstance(evidence, list):
        return []
    return [
        e for e in evidence
        if isinstance(e, dict) and e.get("kind") in AFTER_SALE_EVIDENCE_KINDS
    ]


def _collect_tickets(evidence: list[dict]) -> tuple[bool, list[dict]]:
    """返回 (是否存在售后单证据, 售后单列表)。"""
    has_ticket_evidence = False
    tickets: list[dict] = []
    for e in evidence:
        kind = e.get("kind")
        if kind == "after_sales":
            has_ticket_evidence = True
            for t in e.get("after_sales") or []:
                if isinstance(t, dict):
                    tickets.append(t)
        elif kind == "after_sale_detail":
            has_ticket_evidence = True
            t = e.get("after_sale")
            if isinstance(t, dict):
                tickets.append(t)
    return has_ticket_evidence, tickets


def after_sale_answer_problems(answer: str, evidence, write_result: dict | None = None) -> list[str]:
    """返回面向日志/测试的问题列表；空列表表示回答通过硬校验。

    write_result 为 Agent 实际执行售后写动作的结果：仅当对应取消/退货物流写入真实成功时，
    放行“已为您取消/填写”这类实际动作陈述；未执行/失败仍按原规则禁止。
    """
    ev = _evidence_list(evidence)
    if not ev:
        return []
    text = str(answer or "")
    problems: list[str] = []
    actual_write_action = None
    if isinstance(write_result, dict) and write_result.get("ok"):
        actual_write_action = write_result.get("action")

    # 1) 后端字段名/代码名泄露
    for match in _BACKEND_FIELD_RE.finditer(text):
        problems.append(f"backend_field_leak:{match.group(0)}")

    # 2) 未发生动作/承诺
    for name, pattern in _FORBIDDEN_PROMISE_PATTERNS:
        check_text = text
        if name == "already_acted" and actual_write_action == "after_sale_cancel":
            check_text = re.sub(r"已(?:为您)?取消(?:该)?(?:售后)?(?:申请)?", "", text)
        elif name == "already_acted" and actual_write_action == "after_sale_return":
            check_text = re.sub(r"已(?:为您)?(?:提交|填写)退货物流", "", text)
            check_text = re.sub(r"已(?:为您)?填写", "", check_text)
        if pattern.search(check_text):
            problems.append(f"forbidden_promise:{name}")

    # 3) 规则编号必须来自 evidence（允许当前命中规则、order_policy_rule_id、RAG clauses）
    allowed_rule_ids: set[str] = set()
    for e in ev:
        for key in ("matched_rule_id", "order_policy_rule_id"):
            v = e.get(key)
            if v:
                allowed_rule_ids.add(str(v))
        for c in e.get("clauses") or []:
            if isinstance(c, dict) and c.get("rule_id"):
                allowed_rule_ids.add(str(c["rule_id"]))
    for m in _RULE_ID_RE.finditer(text):
        if m.group(1) not in allowed_rule_ids:
            problems.append(f"unknown_rule_id:{m.group(1)}")

    # 4) 售后单号必须来自 evidence（仅在售后列表/详情 evidence 场景强制）
    has_ticket_evidence, tickets = _collect_tickets(ev)
    allowed_ticket_nos = {
        str(t.get("ticketNo")) for t in tickets if isinstance(t.get("ticketNo"), str) and t.get("ticketNo")
    }
    if has_ticket_evidence:
        for m in _TICKET_NO_RE.finditer(text):
            if m.group(1) not in allowed_ticket_nos:
                problems.append(f"unknown_ticket_no:{m.group(1)}")

        # 5) 售后状态一致性
        allow_approved = any(t.get("status") in ("APPROVED", "RETURNING", "COMPLETED") for t in tickets)
        allow_returning = any(t.get("status") in ("RETURNING", "COMPLETED") for t in tickets)
        allow_refund_done = any(
            t.get("status") == "COMPLETED" and t.get("afterSaleType") != "RETURN_REFUND"
            for t in tickets
        )
        allow_return_done = any(
            t.get("status") == "COMPLETED" and t.get("afterSaleType") == "RETURN_REFUND"
            for t in tickets
        )
        if not allow_approved and _APPROVED_RE.search(text):
            problems.append("status_contradiction:未审核通过却声称已同意/审核通过")
        if not allow_returning and _RETURN_IN_PROGRESS_RE.search(text):
            problems.append("status_contradiction:未处于退货中却声称退货中")
        if not allow_refund_done and _REFUND_DONE_RE.search(text):
            problems.append("status_contradiction:无已完成仅退款却声称已退款")
        if not allow_return_done and _RETURN_DONE_RE.search(text):
            problems.append("status_contradiction:无已完成退货退款却声称已退货退款")

    # 6) 预检结论一致性 + 免责声明 + need_info 提问
    for e in ev:
        if e.get("kind") != "after_sale_precheck":
            continue
        decision = e.get("decision")
        if decision == "eligible":
            if _NEGATIVE_CLAIM_RE.search(text):
                problems.append("precheck_decision_contradiction:eligible_but_negative_claim")
        elif decision in ("ineligible", "need_info", "manual_review"):
            if _POSITIVE_CLAIM_RE.search(text):
                problems.append(f"precheck_decision_contradiction:{decision}_but_positive_claim")
        if decision == "need_info":
            labels = [str(x).strip() for x in (e.get("missing_info") or []) if str(x).strip()]
            has_label = any(label in text for label in labels)
            has_ask = any(w in text for w in ("补充", "提供", "核实", "确认", "请告诉我"))
            if labels and not has_label:
                problems.append("need_info_not_asked:回答未提及需要补充的信息")
            elif not labels and not has_ask:
                problems.append("need_info_not_asked:回答未要求用户补充信息")
        if "仅供参考" not in text or not _DISCLAIMER_FINAL_RE.search(text):
            problems.append("missing_precheck_disclaimer")

    # 去重保持顺序
    deduped: list[str] = []
    for p in problems:
        if p not in deduped:
            deduped.append(p)
    return deduped
