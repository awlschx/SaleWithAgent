"""固定父图 + 每轮动态 DAG。任务按证据依赖调度，不创建或共享专业 Agent checkpoint。"""
from __future__ import annotations

import asyncio
from decimal import Decimal, InvalidOperation
from time import monotonic

from langchain_core.messages import AIMessage, ToolMessage
from langgraph.graph import END, START, StateGraph
from langgraph.runtime import get_runtime

from app.graph1.dag_plan import MAX_COUPONS, MAX_PARALLEL, validate_dag
from app.graph1.graph import GraphContext
from app.graph1.list_queries import list_query_answer
from app.graph1.node import (
    TOOL_REGISTRY, _call_tool, _evidence_for, fallback, make_finalize_node,
    verify_answer, verify_evidence,
)
from app.graph1.state import State
from app import observability
from app.logging import log


LIST_TASKS = {
    "get_cart": ("account_agent", "cart", "购物车"),
    "list_available_coupons": ("coupon_agent", "coupon_templates", "优惠券领取"),
    "list_my_orders": ("order_agent", "orders", "订单状态"),
    "get_my_coupons": ("coupon_agent", "coupons", "已有优惠券"),
}

LABELS = {
    **{tool: label for tool, (_, _, label) in LIST_TASKS.items()},
    "get_my_coupons": "已有优惠券", "get_order_detail": "订单详情",
    "preview_order": "订单金额试算", "list_my_after_sales": "售后单",
    "precheck_after_sale": "售后资格预检", "list_favorites": "收藏商品",
    "search_products": "商品搜索",
}


class CoordinatorState(State):
    task_results: list[dict]


def _budget(timeout):
    deadline = (get_runtime().context or {}).get("deadline")
    return timeout if deadline is None else min(timeout, max(0, deadline - monotonic() - 1))


def _one_evidence(result, kind):
    matches = [e for e in result["evidence"] if e["kind"] == kind]
    if len(matches) != 1:
        raise ValueError("missing_source_evidence")
    return matches[0]


def _bind_args(task, results):
    """只能读取已校验的前驱结果；不支持任意 JSONPath/表达式/脚本。"""
    args = dict(task["args"])
    coupon_rows = None
    for b in task["bindings"]:
        source = results[b["source"]]
        select = b["select"]
        if select in ("cart_items", "selected_cart_items"):
            rows = _one_evidence(source, "cart")["cart"]["items"]
            if select == "selected_cart_items":
                rows = [r for r in rows if r.get("selected") is True]
            if not rows or len(rows) > 20:
                raise ValueError("empty_or_oversized_cart")
            items = []
            for r in rows:
                pid, qty = r["productId"], r["quantity"]
                if type(pid) is not int or pid <= 0 or type(qty) is not int or not 1 <= qty <= 999:
                    raise ValueError("invalid_cart_item")
                item = {"product_id": pid, "quantity": qty}
                if r.get("spec"):
                    item["spec"] = r["spec"]
                items.append(item)
            args[b["arg"]] = items
        elif select == "latest_order_no":
            rows = _one_evidence(source, "orders")["orders"]
            if not rows:
                raise ValueError("no_order")
            args[b["arg"]] = rows[0]["orderNo"]
        elif select == "order_no":
            args[b["arg"]] = _one_evidence(source, "order_detail")["order"]["orderNo"]
        elif select == "usable_coupon_ids":
            coupon_rows = _one_evidence(source, "coupons")["coupons"]
            if any(type(r.get("id")) is not int or r["id"] <= 0 for r in coupon_rows):
                raise ValueError("invalid_user_coupon_id")
            # Java status=ok 已筛过，不能使用 templateId。
            coupon_rows = list({r["id"]: r for r in coupon_rows}.values())
            args[b["arg"]] = None
    return args, coupon_rows


def _validated_args(task, args):
    # 校验实际绑定值，保留未提供参数的默认语义（工具自身会应用默认参数）。
    TOOL_REGISTRY[task["tool"]].args_schema.model_validate(args)
    return args


async def _read(task, args, semaphore, timeout_s, *, step_id=None):
    step = {"step_id": step_id or task["step_id"], "tool": task["tool"],
            "args": _validated_args(task, args)}
    async with semaphore:
        async with asyncio.timeout(_budget(timeout_s)):
            ok, content = await _call_tool(step, agent=task["agent"])
    evidence = _evidence_for(step, content) if ok else []
    if verify_evidence({"plan": [step], "evidence": evidence})["evidence_violations"]:
        # 空商品搜索是成功的空结果，不允许它为后续任务提供 ID。
        if task["tool"] == "search_products" and evidence and all(e["kind"] == "empty" for e in evidence):
            return evidence
        raise ValueError("evidence_invalid")
    if any(e["kind"] in ("error", "rejected", "not_found") for e in evidence):
        raise ValueError("read_rejected")
    return evidence


def _money(value):
    try:
        amount = Decimal(str(value))
    except (InvalidOperation, ValueError):
        raise ValueError("invalid_money") from None
    if not amount.is_finite() or amount < 0:
        raise ValueError("invalid_money")
    return amount


def _preview_amount(evidence, coupon_id):
    if len(evidence) != 1 or evidence[0].get("kind") != "order_preview":
        raise ValueError("invalid_preview")
    p = evidence[0]["preview"]
    if p.get("userCouponId") is not None and p["userCouponId"] != coupon_id:
        raise ValueError("unexpected_coupon")
    return _money(p["payAmount"])


async def _compare_coupons(task, args, rows, semaphore, timeout_s):
    # 每个 trial 都是独立只读 Java 试算，统一并发上限。baseline 不用券。
    candidates = [None] + rows[:MAX_COUPONS]

    async def trial(coupon):
        uid = coupon["id"] if coupon else None
        try:
            evidence = await _read(task, {**args, "coupon_id": uid}, semaphore, timeout_s,
                                   step_id=f"{task['step_id']}:coupon:{uid or 'none'}")
            amount = _preview_amount(evidence, uid)
            return (coupon, amount, evidence)
        except Exception:
            return (coupon, None, [])

    trials = await asyncio.gather(*(trial(c) for c in candidates))
    successful = [t for t in trials if t[1] is not None]
    baseline = trials[0]
    complete = len(successful) == len(trials) and len(rows) <= MAX_COUPONS
    lines = ["订单金额试算（" +
             ("仅已勾选商品" if any(b["select"] == "selected_cart_items" for b in task["bindings"])
              else "购物车全部商品") + "）"]
    for coupon, amount, ev in trials:
        label = (f"{coupon.get('title') or '优惠券'}（券 ID {coupon['id']}）" if coupon else "不使用优惠券")
        if amount is None:
            lines.append(f"- {label}：试算未成功")
            continue
        applied = ev[0]["preview"].get("userCouponId") is not None
        suffix = "（未生效）" if coupon and not applied else ""
        lines.append(f"- {label}：应付 {amount:.2f} 元{suffix}")
    if baseline[1] is not None and successful:
        best = min(successful, key=lambda t: t[1])
        coupon, amount, ev = best
        label = (coupon.get("title") or "该优惠券") if coupon and ev[0]["preview"].get("userCouponId") else "不使用优惠券"
        lines.append(f"{'本次全部候选中' if complete else '已成功试算的候选中'}最低应付 {amount:.2f} 元，"
                     f"方案：{label}。相对无券节省 {baseline[1] - amount:.2f} 元。")
    if not complete:
        lines.append("部分候选未完成试算或超过试算上限，暂不能确认全局最优方案。")
    lines.append("以上以当前试算结果为准，不会创建订单或核销优惠券。")
    return {
        "status": "ok" if complete else "partial" if successful else "failed",
        "evidence": [e for _, _, ev in successful for e in ev],
        "text": "\n".join(lines),
    }


def _render(evidence):
    sections = []
    for e in evidence:
        kind = e["kind"]
        if kind in ("cart", "coupon_templates", "orders", "coupons"):
            sections.append(list_query_answer([e]))
        elif kind == "order_detail":
            r = e["order"]
            lines = [f"订单 {r['orderNo']}：{r['status']}"]
            if r.get("payAmount") is not None:
                lines.append(f"应付金额：{_money(r['payAmount']):.2f} 元")
            if r.get("afterSaleStatusText"):
                lines.append(f"售后状态：{r['afterSaleStatusText']}")
            for item in r.get("items") or []:
                lines.append(f"- {item['productName']} × {item['quantity']}")
            sections.append("\n".join(lines))
        elif kind == "order_preview":
            sections.append(f"订单试算应付 {_money(e['preview']['payAmount']):.2f} 元（以实际结算为准）。")
        elif kind == "after_sales":
            statuses = {"PENDING_REVIEW": "售后待审核", "APPROVED": "退货待寄回",
                        "RETURNING": "退货中", "COMPLETED": "售后已完成",
                        "REJECTED": "售后已拒绝", "CANCELLED": "售后已取消"}
            lines = [f"- {r['ticketNo']}（订单 {r['orderNo']}）：{statuses.get(r['status'], '状态待确认')}"
                     for r in e["after_sales"]]
            sections.append("售后单查询\n" + "\n".join(lines) if lines else "本次查询没有找到售后单。")
        elif kind == "after_sale_precheck":
            missing = e.get("missing_info") or []
            question = ("\n请补充：" + "、".join(map(str, missing)) if missing else "\n请补充具体情况。") if e.get("decision") == "need_info" else ""
            amount = ("\n预检可退金额上限：" + f"{_money(e['max_refund_amount']):.2f} 元"
                      if e.get("max_refund_amount") is not None else "")
            sections.append("售后资格预检：" + str(e.get("message") or "暂无法提供结论") + question + amount +
                            "\n预检仅供参考，最终以实际提交和系统审核为准。")
        elif kind == "favorites":
            lines = [f"- {r['name']}" for r in e["products"]]
            sections.append("收藏商品\n" + "\n".join(lines) if lines else "您的收藏商品列表为空。")
        elif kind == "product":
            sections.append(f"{e['product_id']}｜{e['name']}｜{_money(e['price']):.2f}元")
        elif kind == "empty":
            sections.append("本次搜索没有找到符合条件的商品。")
        else:
            raise ValueError("unsupported_evidence")
    return "\n".join(sections)


def make_schedule_node(timeout_s, approval_tools):
    async def schedule(state):
        messages = state.get("messages") or []
        text = str(messages[-1].content) if messages else ""
        try:
            tasks = validate_dag(state.get("plan") or [], user_text=text,
                                 approval_tools=approval_tools)
        except (ValueError, TypeError, KeyError):
            log.warning("coordinator rejected invalid DAG")
            return {"failure_code": "planner_invalid", "task_results": []}

        results = {}
        pending = {t["step_id"]: t for t in tasks}
        running = {}
        semaphore = asyncio.Semaphore(MAX_PARALLEL)
        log.info("dag start tasks=%s edges=%s", len(tasks),
                 sum(len(t["depends_on"]) for t in tasks))

        async def run(task):
            tid, tool = task["step_id"], task["tool"]
            label = LABELS[tool]
            result = {"task_id": tid, "agent": task["agent"], "tool": tool,
                      "status": "failed", "evidence": [], "text": f"{label}暂时查询失败，请稍后再试。"}
            started = monotonic()
            try:
                args, coupons = _bind_args(task, results)
                if coupons is not None:
                    result.update(await _compare_coupons(task, args, coupons, semaphore, timeout_s))
                else:
                    evidence = await _read(task, args, semaphore, timeout_s)
                    result.update(status="ok", evidence=evidence, text=_render(evidence))
            except TimeoutError:
                result["text"] = f"{label}查询超时，请稍后再试。"
            except Exception as e:
                log.warning("dag task rejected task_id=%s type=%s", tid, type(e).__name__)
            log.info("dag task finished task_id=%s agent=%s tool=%s status=%s duration_ms=%.1f",
                     tid, task["agent"], tool, result["status"], (monotonic()-started)*1000)
            observability.record_dag_task(agent=task["agent"], tool=tool, status=result["status"],
                                          duration_s=monotonic()-started)
            return result

        try:
            # 动态就绪队列：某个任务完成立即解锁其子任务，不等待同层其他慢任务。
            while pending or running:
                for tid, task in list(pending.items()):
                    deps = task["depends_on"]
                    if not all(d in results for d in deps):
                        continue
                    del pending[tid]
                    if any(results[d]["status"] != "ok" for d in deps):
                        results[tid] = {"task_id": tid, "tool": task["tool"], "agent": task["agent"],
                                        "status": "blocked", "evidence": [],
                                        "text": f"{LABELS[task['tool']]}未执行：依赖的查询未成功。"}
                        log.info("dag task blocked task_id=%s", tid)
                        observability.record_dag_task(agent=task["agent"], tool=task["tool"],
                                                      status="blocked", duration_s=0)
                    else:
                        running[asyncio.create_task(run(task))] = tid
                if running:
                    finished, _ = await asyncio.wait(running, return_when=asyncio.FIRST_COMPLETED)
                    for f in finished:
                        results[running.pop(f)] = f.result()
                elif pending and not any(all(d in results for d in t["depends_on"]) for t in pending.values()):
                    raise RuntimeError("DAG scheduling stalled")
        finally:
            # 整轮超时/断流取消时不能遗留后台业务查询。
            for job in running:
                job.cancel()
            if running:
                await asyncio.gather(*running, return_exceptions=True)
        return {"task_results": [results[t["step_id"]] for t in tasks]}

    return schedule


def merge_results(state):
    ordered = state["task_results"]
    if not any(r["status"] in ("ok", "partial") for r in ordered):
        return {"failure_code": "tool_error"}
    # 仅 search_products 的已验证行需要进入既有 focus/商品守卫的 ToolMessage 证据格式。
    # 其它领域结果继续保存在 evidence，避免将账户私有明细混入历史模型工具消息。
    search_msgs = [
        ToolMessage(content=r["text"], name="search_products", tool_call_id=f"dag:{r['task_id']}")
        for r in ordered if r["tool"] == "search_products" and r["status"] == "ok"
    ]
    return {"messages": [*search_msgs, AIMessage(content="\n\n".join(r["text"] for r in ordered))],
            "evidence": [e for r in ordered for e in r.get("evidence", [])]}


def build_dag_coordinator(*, focus_store=None, memory_store=None, timeout_s=10, approval_tools=()):
    """简单并行与 Supervisor DAG 共用同一个调度器，只在启动时编译。"""
    graph = StateGraph(CoordinatorState, context_schema=GraphContext)
    graph.add_node("schedule", make_schedule_node(timeout_s, frozenset(approval_tools)))
    graph.add_node("merge", merge_results)
    graph.add_node("verify_answer", verify_answer)
    graph.add_node("fallback", fallback)
    graph.add_node("finalize", make_finalize_node(focus_store, memory_store))
    graph.add_edge(START, "schedule")
    graph.add_conditional_edges("schedule", lambda s: "fallback" if s.get("failure_code") else "merge",
                                ["fallback", "merge"])
    graph.add_conditional_edges("merge", lambda s: "fallback" if s.get("failure_code") else "verify_answer",
                                ["fallback", "verify_answer"])
    graph.add_conditional_edges("verify_answer", lambda s: "fallback" if s.get("answer_violations") else "finalize",
                                ["fallback", "finalize"])
    graph.add_edge("fallback", "finalize")
    graph.add_edge("finalize", END)
    return graph.compile()


# 已有测试/兼容入口，固定列表协调器现已升级为同一个动态调度器。
build_list_coordinator = build_dag_coordinator
