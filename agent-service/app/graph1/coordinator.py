"""购物车与领券中心的并行只读任务。分支只提交查询结果，由父图统一回答、校验和收尾。"""
import asyncio
import operator
from time import monotonic
from typing import Annotated

from langchain_core.messages import AIMessage
from langgraph.graph import END, START, StateGraph
from langgraph.runtime import get_runtime

from app.graph1.agents import AGENTS
from app.graph1.graph import GraphContext
from app.graph1.list_queries import list_query_answer
from app.graph1.node import (
    READ_ONLY_TOOLS, SIDE_EFFECT_TOOLS, _call_tool, _evidence_for, fallback,
    make_finalize_node, verify_answer, verify_evidence,
)
from app.graph1.state import State
from app.logging import log


# 固定由服务端分配身份和工具，任务参数不接受模型或用户指定的工具名。
LIST_TASKS = {
    "get_cart": ("account_agent", "cart", "购物车"),
    "list_available_coupons": ("coupon_agent", "coupon_templates", "领券中心"),
    "list_my_orders": ("order_agent", "orders", "最近订单"),
}


class CoordinatorState(State):
    task_results: Annotated[list[dict], operator.add]


def make_read_worker(tool, timeout_s):
    agent, kind, label = LIST_TASKS[tool]

    async def read(state):
        step = {"step_id": kind, "tool": tool, "args": {}}
        result = {"task_id": kind, "tool": tool, "agent": agent, "ok": False,
                  "text": f"{label}暂时查询失败，请稍后重试。"}
        try:
            if tool not in AGENTS[agent].allowed_tools or tool not in READ_ONLY_TOOLS or tool in SIDE_EFFECT_TOOLS:
                raise ValueError("read worker tool not allowed")
            deadline = (get_runtime().context or {}).get("deadline")
            # 给父图汇总、校验和 SSE 收尾留出预算。
            budget = timeout_s if deadline is None else min(timeout_s, max(0, deadline - monotonic() - 1))
            async with asyncio.timeout(budget):
                ok, content = await _call_tool(step, agent=agent)
            evidence = _evidence_for(step, content) if ok else []
            checks = verify_evidence({"plan": [step], "evidence": evidence})
            if not checks["evidence_violations"] and all(e["kind"] == kind for e in evidence):
                result.update(ok=True, text=list_query_answer(evidence), evidence=evidence)
        except TimeoutError:
            result["text"] = f"{label}查询超时，请稍后重试。"
        except Exception:
            log.exception("read task failed agent=%s task_id=%s", agent, kind)
        log.info("read task finished agent=%s task_id=%s ok=%s", agent, kind, result["ok"])
        return {"task_results": [result]}

    return read


def merge_results(state):
    results = {r["tool"]: r for r in state["task_results"]}
    ordered = [results[step["tool"]] for step in state["plan"]]
    if not any(r["ok"] for r in ordered):
        return {"failure_code": "tool_error"}
    return {"messages": [AIMessage(content="\n\n".join(r["text"] for r in ordered))],
            "evidence": [e for r in ordered for e in r.get("evidence", [])]}


def build_list_coordinator(*, focus_store=None, memory_store=None, timeout_s=10):
    graph = StateGraph(CoordinatorState, context_schema=GraphContext)
    workers = []
    for tool, (agent, _, _) in LIST_TASKS.items():
        workers.append(agent)
        graph.add_node(agent, make_read_worker(tool, timeout_s))
        graph.add_edge(agent, "merge")
    graph.add_node("merge", merge_results)
    graph.add_conditional_edges(START, lambda s: [LIST_TASKS[step["tool"]][0] for step in s["plan"]],
                                workers)
    graph.add_node("verify_answer", verify_answer)
    graph.add_node("fallback", fallback)
    graph.add_node("finalize", make_finalize_node(focus_store, memory_store))
    graph.add_conditional_edges("merge", lambda s: "fallback" if s.get("failure_code") else "verify_answer",
                                ["fallback", "verify_answer"])
    graph.add_conditional_edges("verify_answer", lambda s: "fallback" if s.get("answer_violations") else "finalize",
                                ["fallback", "finalize"])
    graph.add_edge("fallback", "finalize")
    graph.add_edge("finalize", END)
    return graph.compile()
