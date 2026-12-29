# -*- coding: utf-8 -*-
"""第二阶段调度器：每个 Agent 独立 checkpoint thread。

- 会话级共享数据：DB 历史、Redis focus、Java 画像、语义记忆；
- 每个 Agent 独立 thread_id = conversation:{cid}:agent:{agent_id}，各自保存 checkpoint/消息/中断；
- 每个 Agent 子图由 build_graph(fixed_agent=...) 独立编译，只装配该 Agent 的 prompt/槽位/工具权限；
- 新会话/切换到该 Agent 时，如果该 Agent thread 尚未建立，使用 DB 最近历史初始化；
  已有 thread 只追加本轮用户消息，不与其他 Agent 的 checkpoint 消息混写；
- 有挂起 HITL interrupt 的 Agent thread 直接恢复（Command(resume=...)），不重新路由；
- router clarify 使用独立轻量 clarify 图，不进入任何 Agent thread。
"""
from __future__ import annotations

from dataclasses import dataclass, field
from time import monotonic
from typing import Any

from langgraph.types import Command

from app import observability
from app.graph1.agents import filter_focus_for_agent, get_agent
from app.graph1.router import RouteDecision, build_clarify_question
from app.graph1.list_queries import list_query_tools
from app.graph1.coordinator import LIST_TASKS
from app.graph1.dag_plan import validate_dag
from app.logging import log


def agent_thread_config(conversation_id: int | None, agent_id: str) -> dict:
    """独立 Agent checkpoint thread 配置。"""
    return {
        "configurable": {
            "thread_id": f"conversation:{conversation_id}:agent:{agent_id}",
        },
        "recursion_limit": 20,
    }


@dataclass
class DispatchPlan:
    graph: Any
    run_input: Any
    run_config: dict
    context: dict = field(default_factory=dict)
    agent: str | None = None
    layer: str | None = None


class AgentDispatcher:
    def __init__(self, *, router, agent_graphs: dict[str, Any], clarify_graph, list_coordinator=None,
                 approval_tools=()):
        self.router = router
        self.agent_graphs = dict(agent_graphs)
        self.clarify_graph = clarify_graph
        self.list_coordinator = list_coordinator
        self.approval_tools = frozenset(approval_tools)

    async def _snapshot(self, graph, config):
        try:
            return await graph.aget_state(config)
        except Exception as e:
            log.warning("agent checkpoint aget_state failed thread=%s err=%r",
                        (config.get("configurable") or {}).get("thread_id"), e)
            return None

    async def resolve_run(self, *, messages: list, user_message: str,
                          conversation_id: int | None, focus: dict | None = None,
                          profile: dict | None = None, memories: list | None = None,
                          deadline: float | None = None):
        """返回 DispatchPlan（由 stream.sse_events 调用，兼容旧 FakeAgent 路径）。"""
        # 1) 先检查挂起的 HITL interrupt：不能在等待确认时重新走意图路由
        pending_agent = None
        for agent_id, graph in self.agent_graphs.items():
            snapshot = await self._snapshot(graph, agent_thread_config(conversation_id, agent_id))
            interrupts = getattr(snapshot, "interrupts", None) if snapshot is not None else None
            if interrupts:
                pending_agent = agent_id
                break
        if pending_agent:
            graph = self.agent_graphs[pending_agent]
            agent_focus = filter_focus_for_agent(pending_agent, focus)
            plan = DispatchPlan(
                graph=graph,
                run_input=Command(resume=user_message),
                run_config=agent_thread_config(conversation_id, pending_agent),
                context={
                    "focus": agent_focus,
                    "conversation_focus": focus,
                    "route_layer": "pending_interrupt",
                    "route_candidates": [pending_agent],
                    "route_kind": "business",
                },
                agent=pending_agent,
                layer="pending_interrupt",
            )
            self._record("pending_interrupt", pending_agent, "resume", 1.0, 0.0)
            return plan

        tools = list_query_tools(user_message)
        if len(tools) > 1 and self.approval_tools.intersection(tools):
            # 管理员标记需审批的工具不能由批量只读协调器绕过，也不能悄悄丢掉一项请求。
            self._record("rule", "none", "clarify", 1.0, 0.0)
            return DispatchPlan(
                graph=self.clarify_graph, run_input={"messages": messages}, run_config={},
                context={"focus": focus, "conversation_focus": focus,
                         "route_clarify_question": "这几项查询中有需要单独确认的操作，请分开提交，我会逐项处理。"},
                layer="rule",
            )
        if (self.list_coordinator is not None and len(tools) > 1
                and all(tool in LIST_TASKS for tool in tools)
                and not self.approval_tools.intersection(tools)):
            self._record("rule", "coordinator", "route", 1.0, 0.0)
            return DispatchPlan(
                graph=self.list_coordinator,
                run_input={"messages": messages, "intent": {"goal": "cart"},
                           "plan": [{"tool": tool, "step_id": LIST_TASKS[tool][1],
                                     "agent": LIST_TASKS[tool][0]} for tool in tools]},
                run_config={}, context={"focus": focus, "conversation_focus": focus},
                agent="coordinator", layer="rule",
            )

        # 2) 三层意图路由
        started = monotonic()
        decision: RouteDecision
        try:
            raw = await self.router.route(user_message)
            decision = raw if isinstance(raw, RouteDecision) else RouteDecision.model_validate(raw)
        except Exception as e:
            log.warning("agent dispatcher router failed, clarify: %r", e)
            decision = RouteDecision(
                agent=None, layer="router_error", confidence=0.0, candidates=[],
                clarify=True, question=build_clarify_question([], reason="router_error"),
            )
        duration = monotonic() - started
        if decision.dag_tasks and not decision.clarify and self.list_coordinator is not None:
            try:
                tasks = validate_dag(decision.dag_tasks, user_text=user_message,
                                     approval_tools=self.approval_tools)
            except (ValueError, TypeError, KeyError):
                decision = RouteDecision(layer=decision.layer, clarify=True, reason="invalid_dag",
                                         question="这几项查询需要进一步确认，请分开说明您的需求。")
            else:
                self._record(decision.layer, "coordinator", "route", decision.confidence, duration)
                return DispatchPlan(
                    graph=self.list_coordinator,
                    run_input={"messages": messages, "intent": {"goal": "cross_domain"},
                               "plan": tasks},
                    run_config={},
                    context={"focus": focus, "conversation_focus": focus,
                             "route_layer": decision.layer, "route_confidence": decision.confidence,
                             "route_candidates": decision.candidates, "route_kind": "business"},
                    agent="coordinator", layer=decision.layer,
                )
        agent_id = decision.agent if get_agent(decision.agent) else None
        clarify = bool(decision.clarify or not agent_id)
        layer = str(decision.layer or "unknown")
        confidence = float(decision.confidence or 0.0)
        self._record(layer, agent_id or "none", "clarify" if clarify else "route",
                     confidence, duration)

        # 3) 无召回/低置信/异常：clarify 轻量图；不建立 Agent thread，不进入 parser/planner
        if clarify:
            question = decision.question or build_clarify_question(list(decision.candidates or []))
            return DispatchPlan(
                graph=self.clarify_graph,
                run_input={"messages": messages},
                run_config={"recursion_limit": 20},
                context={
                    "focus": focus,
                    "conversation_focus": focus,
                    "route_clarify_question": question,
                    "route_layer": layer,
                    "route_confidence": confidence,
                    "route_candidates": list(decision.candidates or []),
                    "route_kind": decision.route,
                },
                agent=None,
                layer=layer,
            )

        # 4) 选中 Agent 独立 thread
        graph = self.agent_graphs[agent_id]
        config = agent_thread_config(conversation_id, agent_id)
        snapshot = await self._snapshot(graph, config)
        values = getattr(snapshot, "values", None) if snapshot is not None else None
        if isinstance(values, dict) and values.get("messages"):
            # 该 Agent 已有自己的上下文/checkpoint：只追加当前消息
            run_input = {"messages": [("user", user_message)]}
        else:
            # 新 Agent thread：用 DB 最近会话历史初始化，保持基本跨会话指代；之后独立演进
            run_input = {"messages": messages}
        agent_focus = filter_focus_for_agent(agent_id, focus)
        return DispatchPlan(
            graph=graph,
            run_input=run_input,
            run_config=config,
            context={
                "focus": agent_focus,
                "conversation_focus": focus,
                "route_layer": layer,
                "route_confidence": confidence,
                "route_candidates": list(decision.candidates or []),
                "route_kind": decision.route,
            },
            agent=agent_id,
            layer=layer,
        )

    def _record(self, layer: str, agent: str, outcome: str, confidence: float,
                duration_s: float) -> None:
        log.info("dispatch layer=%s agent=%s outcome=%s", layer, agent, outcome)
        try:
            observability.record_intent_route(
                layer=layer, agent=agent, outcome=outcome,
                confidence=confidence, duration_s=duration_s,
            )
        except Exception:
            pass
