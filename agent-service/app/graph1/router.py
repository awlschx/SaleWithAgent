# -*- coding: utf-8 -*-
"""三层意图路由（第一阶段：router 选 Agent，执行图/安全门禁复用 graph1）。

L1 规则匹配：高精度确定性规则，命中直接路由；
L2 Embedding 召回：用户消息 → Milvus `intent_examples` 索引 topK → 候选 Agent；
   没有召回/索引不可用/embedding 失败 → 直接 clarify（用户确认策略）；
L3 LLM 受限分类：只在 L2 候选 Agent 中选择，confidence > 阈值（默认 0.80）
   → 进入对应 Agent；否则 clarify 询问用户。

注意：router 只决定 Agent，不抽取槽位/不选择工具/不写业务数据；
现有 parser/planner/tool 执行/审批/UI 交接安全门禁全部继续生效。
"""
from __future__ import annotations

import asyncio
import hashlib
import re
from dataclasses import dataclass
from pathlib import Path
from time import monotonic
from typing import Literal

import yaml
from langchain_core.messages import HumanMessage, SystemMessage
from pydantic import BaseModel, Field
from pymilvus import DataType, MilvusClient

from app import observability
from app.embedding import EMBED_DIM
from app.graph1.agents import AGENTS, ALL_AGENTS
from app.graph1.dag_plan import DagTask, supervisor_task_catalog, validate_dag
from app.graph1.list_queries import list_query_tools
from app.logging import log
from app.milvus import get_milvus

INTENT_COLLECTION = "intent_examples"
INTENT_INDEX_VERSION = "intent_examples_v1"


class IntentRecallError(RuntimeError):
    pass


class RouteDecision(BaseModel):
    """路由结果（同时作为图状态输出）。"""

    agent: str | None = None
    layer: str = "embedding"
    confidence: float = 0.0
    candidates: list[str] = Field(default_factory=list)
    clarify: bool = False
    question: str = ""
    rule_id: str | None = None
    reason: str = ""
    # 第二阶段根因修复：L3 显式区分业务任务 / 非业务（闲聊、个人信息、陈述）
    route: Literal["business", "no_business"] = "business"
    dag_tasks: list[DagTask] = Field(default_factory=list)


class AgentRouteResult(BaseModel):
    """L3 结构化输出：先判断 business / no_business，再给业务候选 Agent。"""

    route: Literal["business", "no_business"] = Field(
        description="business=用户要办理具体业务；no_business=闲聊/自我介绍/个人信息陈述/仅记录，不要求执行业务任务"
    )
    agent: str = Field(
        default="",
        description="business 时必须且只能是候选 Agent id 之一；no_business 时填 general_agent 或留空",
    )
    confidence: float = Field(description="对 route 判断或业务分类的置信度，0~1")
    reason: str = Field(default="", description="简短分类依据，不输出给用户")
    alternatives: list[str] = Field(default_factory=list, description="其它候选 Agent id，可为空")


class SupervisorRouteResult(AgentRouteResult):
    mode: Literal["single", "dag", "clarify"] = "single"
    tasks: list[DagTask] = Field(default_factory=list)
    question: str = ""


@dataclass(frozen=True)
class CompiledRule:
    id: str
    agent: str
    priority: int
    patterns: tuple[re.Pattern, ...]


def rules_path() -> Path:
    return Path(__file__).resolve().parent.parent / "intent_rules.yaml"


def load_rules(path: str | Path | None = None) -> list[CompiledRule]:
    """加载并校验 L1 规则；非法规则直接 fail closed（启动时报错）。"""
    p = Path(path) if path else rules_path()
    data = yaml.safe_load(p.read_text(encoding="utf-8")) or {}
    if not isinstance(data, dict) or not isinstance(data.get("rules"), list):
        raise ValueError(f"意图规则文件格式非法: {p}")
    out: list[CompiledRule] = []
    seen: set[str] = set()
    for raw in data["rules"]:
        if not isinstance(raw, dict):
            raise ValueError(f"意图规则条目非法: {raw!r}")
        rule_id = str(raw.get("id") or "").strip()
        agent = str(raw.get("agent") or "").strip()
        if not rule_id or rule_id in seen:
            raise ValueError(f"意图规则 id 缺失或重复: {rule_id!r}")
        if agent not in AGENTS:
            raise ValueError(f"意图规则 {rule_id} 指向未知 Agent: {agent!r}")
        seen.add(rule_id)
        priority = int(raw.get("priority") or 0)
        patterns = []
        for pat in raw.get("patterns") or []:
            if not isinstance(pat, str) or not pat.strip():
                raise ValueError(f"意图规则 {rule_id} 含空 pattern")
            try:
                patterns.append(re.compile(pat, re.IGNORECASE))
            except re.error as e:
                raise ValueError(f"意图规则 {rule_id} pattern 非法 {pat!r}: {e}") from e
        if not patterns:
            raise ValueError(f"意图规则 {rule_id} 至少需要一个 pattern")
        out.append(CompiledRule(id=rule_id, agent=agent, priority=priority,
                                patterns=tuple(patterns)))
    if not out:
        raise ValueError("意图规则至少需要一条")
    # 高优先级先匹配；同优先级保持文件顺序
    return sorted(out, key=lambda r: -r.priority)


def match_rule(text: str, rules: list[CompiledRule] | None = None) -> RouteDecision | None:
    normalized = " ".join(str(text or "").split()).strip()
    if not normalized:
        return None
    reads = list_query_tools(normalized)
    if len(reads) == 1:
        agent = {"get_cart": "account_agent", "list_my_orders": "order_agent",
                 "list_available_coupons": "coupon_agent", "get_my_coupons": "coupon_agent"}[reads[0]]
        return RouteDecision(agent=agent, layer="rule", confidence=1.0, candidates=[agent],
                             rule_id="exact_list_query")
    if set(list_query_tools(normalized)) == {"get_cart", "list_available_coupons"}:
        return RouteDecision(agent="account_agent", layer="rule", confidence=1.0,
                             candidates=["account_agent"], rule_id="cart_and_available_coupons")
    for rule in (rules if rules is not None else default_rules()):
        if any(pat.search(normalized) for pat in rule.patterns):
            return RouteDecision(
                agent=rule.agent, layer="rule", confidence=1.0,
                candidates=[rule.agent], clarify=False, rule_id=rule.id,
                route="no_business" if rule.agent == "general_agent" else "business",
            )
    return None


_DEFAULT_RULES: list[CompiledRule] | None = None


def default_rules() -> list[CompiledRule]:
    global _DEFAULT_RULES
    if _DEFAULT_RULES is None:
        _DEFAULT_RULES = load_rules()
    return _DEFAULT_RULES


def _agent_user_label(agent_id: str) -> str:
    cfg = AGENTS.get(agent_id)
    return cfg.user_label if cfg else agent_id


def build_clarify_question(candidate_agents: list[str] | tuple[str, ...] | None,
                           *, reason: str = "") -> str:
    """确定性 clarify 文案：让用户在候选 Agent/业务类型中选择；不调用工具。"""
    valid = [a for a in dict.fromkeys(candidate_agents or []) if a in AGENTS]
    if valid:
        lines = [
            "我还不太确定您的具体需求，您是想办理以下哪一类？",
            *[f"{idx}. {_agent_user_label(agent_id)}" for idx, agent_id in enumerate(valid[:3], start=1)],
            "请回复序号或直接补充说明。",
        ]
        return "\n".join(lines)
    if reason == "no_recall":
        return ("我暂时没太听明白您的需求，您可以具体说说想查商品、查订单、"
                "办理售后，还是管理购物车/地址吗？")
    return ("我暂时没太理解您的需求，您可以再具体说说想做什么吗？"
            "例如：找商品、查订单、申请售后、领优惠券或管理地址。")


def _intent_example_schema():
    schema = MilvusClient.create_schema(auto_id=False, enable_dynamic_field=False)
    schema.add_field(field_name="id", datatype=DataType.VARCHAR, is_primary=True, max_length=64)
    schema.add_field(field_name="agent", datatype=DataType.VARCHAR, max_length=64)
    schema.add_field(field_name="example", datatype=DataType.VARCHAR, max_length=512)
    schema.add_field(field_name="vector", datatype=DataType.FLOAT_VECTOR, dim=EMBED_DIM)
    schema.add_field(field_name="version", datatype=DataType.VARCHAR, max_length=32)
    return schema


def _example_id(agent_id: str, example: str) -> str:
    return "ex:" + hashlib.sha1(f"{agent_id}:{example}".encode("utf-8")).hexdigest()[:24]


def _search_intent_examples(client, query_vector: list[float], top_k: int) -> list[dict]:
    if not client.has_collection(INTENT_COLLECTION):
        return []
    try:
        client.load_collection(INTENT_COLLECTION)
    except Exception:
        pass
    hits = client.search(
        collection_name=INTENT_COLLECTION,
        data=[[float(x) for x in query_vector]],
        limit=max(1, int(top_k)),
        search_params={"metric_type": "COSINE", "params": {"ef": 128}},
        output_fields=["agent", "example", "version"],
        anns_field="vector",
        timeout=2.0,
    )
    rows = hits[0] if hits else []
    out: list[dict] = []
    for hit in rows or []:
        entity = hit.get("entity") if isinstance(hit, dict) else getattr(hit, "entity", None)
        if entity is None:
            entity = hit
        def _f(key, default=None):
            if isinstance(entity, dict):
                return entity.get(key, default)
            return getattr(entity, key, default)
        agent = _f("agent")
        if not agent:
            continue
        try:
            score = float(hit.get("distance", 0.0) if isinstance(hit, dict) else getattr(hit, "distance", 0.0))
        except (TypeError, ValueError):
            score = 0.0
        out.append({"agent": str(agent), "score": score, "example": str(_f("example") or "")})
    return out


class IntentExampleIndex:
    """Milvus `intent_examples` 索引：Agent 典型表达 → embedding → topK 召回。"""

    def __init__(self, *, embed_model=None, milvus_getter=None,
                 examples_by_agent: dict[str, tuple[str, ...]] | None = None):
        self._embed_model = embed_model
        self._milvus_getter = milvus_getter
        self._examples_by_agent = examples_by_agent or {
            cfg.agent_id: cfg.examples for cfg in ALL_AGENTS
        }
        self._seeded = False
        self._seed_lock = asyncio.Lock()

    def _embed(self):
        if self._embed_model is None:
            from app.tools import embed_model
            self._embed_model = embed_model
        return self._embed_model

    def _milvus(self):
        return self._milvus_getter() if self._milvus_getter else get_milvus()

    async def ensure_seeded(self) -> None:
        if self._seeded:
            return
        async with self._seed_lock:
            if self._seeded:
                return
            examples = [
                (agent_id, example)
                for agent_id, values in self._examples_by_agent.items()
                for example in values
            ]
            if not examples:
                self._seeded = True
                return
            client = self._milvus()
            has_collection = await asyncio.to_thread(client.has_collection, INTENT_COLLECTION)
            if has_collection:
                # 已有索引：只确保 loaded；seed 更新通过重建脚本发布（避免每次启动重复 embedding）
                try:
                    await asyncio.to_thread(client.load_collection, INTENT_COLLECTION)
                except Exception as e:
                    log.warning("intent_examples load failed: %r", e)
                self._seeded = True
                return
            vectors = await self._embed().aembed_documents([example for _, example in examples])
            if not isinstance(vectors, (list, tuple)) or len(vectors) != len(examples):
                raise IntentRecallError("意图示例向量数量不匹配")
            rows = []
            for (agent_id, example), vec in zip(examples, vectors):
                if not isinstance(vec, (list, tuple)) or len(vec) != EMBED_DIM:
                    raise IntentRecallError("意图示例向量维度不匹配")
                rows.append({
                    "id": _example_id(agent_id, example),
                    "agent": agent_id,
                    "example": example[:512],
                    "vector": [float(x) for x in vec],
                    "version": INTENT_INDEX_VERSION,
                })

            def _create_and_insert():
                index_params = client.prepare_index_params()
                index_params.add_index(field_name="vector", index_type="AUTOINDEX", metric_type="COSINE")
                client.create_collection(
                    collection_name=INTENT_COLLECTION,
                    schema=_intent_example_schema(),
                    index_params=index_params,
                )
                client.upsert(collection_name=INTENT_COLLECTION, data=rows)
                client.load_collection(INTENT_COLLECTION)

            await asyncio.to_thread(_create_and_insert)
            self._seeded = True
            log.info("intent_examples seeded count=%d version=%s", len(rows), INTENT_INDEX_VERSION)

    async def recall(self, query: str, *, top_k: int = 8) -> list[dict]:
        await self.ensure_seeded()
        try:
            query_vec = await self._embed().aembed_query(query)
        except Exception as e:
            raise IntentRecallError(f"意图 query embedding 失败: {e!r}") from e
        if not isinstance(query_vec, (list, tuple)) or len(query_vec) != EMBED_DIM:
            raise IntentRecallError("意图 query 向量维度不匹配")
        client = self._milvus()
        try:
            hits = await asyncio.to_thread(
                _search_intent_examples, client, [float(x) for x in query_vec], int(top_k))
        except Exception as e:
            raise IntentRecallError(f"意图示例向量检索失败: {e!r}") from e
        return hits


class IntentRouter:
    """三层意图路由编排器（L1 rule → L2 embedding → L3 LLM 受限分类）。"""

    def __init__(self, *, classifier_llm=None, example_index: IntentExampleIndex | None = None,
                 top_k_examples: int = 8, max_candidates: int = 3,
                 confidence_threshold: float = 0.80, llm_timeout_s: float = 6.0,
                 supervisor_llm=None, approval_tools=()):
        self.classifier_llm = classifier_llm
        self.example_index = example_index or IntentExampleIndex()
        self.top_k_examples = max(1, int(top_k_examples))
        self.max_candidates = max(1, int(max_candidates))
        self.confidence_threshold = float(confidence_threshold)
        self.llm_timeout_s = float(llm_timeout_s)
        self.supervisor_llm = supervisor_llm
        self.approval_tools = frozenset(approval_tools)

    async def prewarm(self) -> None:
        await self.example_index.ensure_seeded()

    async def route(self, user_text: str) -> RouteDecision:
        text = " ".join(str(user_text or "").split()).strip()
        rule = match_rule(text)
        # 完整列表查询/问候走 L1，其余由 Supervisor 一次判断并生成必要的跨域计划。
        if self.supervisor_llm is not None and text:
            if rule is not None and (len(list_query_tools(text)) == 1 or rule.route == "no_business"):
                return rule
            return await self._supervise(text, rule)
        if rule is not None:
            return rule
        # L2：embedding 召回；没有召回/失败 → 直接 clarify（用户明确策略）
        hits: list[dict] = []
        try:
            hits = await self.example_index.recall(text, top_k=self.top_k_examples)
        except Exception as e:
            log.warning("intent L2 embedding recall failed, clarify: %r", e)
            return RouteDecision(
                agent=None, layer="embedding", confidence=0.0, candidates=[],
                clarify=True, question=build_clarify_question([], reason="recall_error"),
                reason="recall_error",
            )
        candidate_pairs: list[tuple[str, float, str]] = []
        seen_agents: set[str] = set()
        for hit in sorted(hits, key=lambda h: float(h.get("score", 0.0)), reverse=True):
            agent_id = str(hit.get("agent") or "")
            # topK 召回只用于业务路由候选；非业务由 L3 的 no_business 轴独立判断
            if agent_id not in AGENTS or agent_id == "general_agent" or agent_id in seen_agents:
                continue
            seen_agents.add(agent_id)
            candidate_pairs.append((agent_id, float(hit.get("score", 0.0)), str(hit.get("example") or "")))
            if len(candidate_pairs) >= self.max_candidates:
                break
        candidates = [p[0] for p in candidate_pairs]
        if not candidates or not text:
            return RouteDecision(
                agent=None, layer="embedding", confidence=0.0, candidates=[],
                clarify=True, question=build_clarify_question([], reason="no_recall"),
                reason="no_recall",
            )
        # L3：LLM 只能在 L2 候选中选择
        if self.classifier_llm is None:
            return RouteDecision(
                agent=None, layer="embedding_llm", confidence=0.0, candidates=candidates,
                clarify=True, question=build_clarify_question(candidates), reason="classifier_unavailable",
            )
        try:
            raw = await asyncio.wait_for(
                self._classify(text, candidate_pairs), timeout=self.llm_timeout_s)
            result = AgentRouteResult.model_validate(raw)
        except Exception as e:
            log.warning("intent L3 classify failed, clarify: %r", e)
            return RouteDecision(
                agent=None, layer="embedding_llm", confidence=0.0, candidates=candidates,
                clarify=True, question=build_clarify_question(candidates), reason="classifier_error",
            )
        agent_id = str(result.agent or "").strip()
        try:
            confidence = max(0.0, min(1.0, float(result.confidence)))
        except (TypeError, ValueError):
            confidence = 0.0
        # 根因修复：非业务消息直接走 general_agent，不受 topK 业务候选限制；
        # 业务消息仍然只能在 L2 topK 候选内选择，> 0.80 才放行，否则 clarify。
        if result.route == "no_business":
            return RouteDecision(
                agent="general_agent", layer="embedding_llm", confidence=confidence,
                candidates=candidates, clarify=False, reason=result.reason or "",
                route="no_business",
            )
        if not candidates or agent_id not in candidates:
            log.warning("intent L3 business agent outside candidates: agent=%s candidates=%s",
                        agent_id, candidates)
            return RouteDecision(
                agent=None, layer="embedding_llm", confidence=confidence, candidates=candidates,
                clarify=True, question=build_clarify_question(candidates),
                reason="agent_outside_candidates", route="business",
            )
        if confidence > self.confidence_threshold:
            return RouteDecision(
                agent=agent_id, layer="embedding_llm", confidence=confidence,
                candidates=candidates, clarify=False, reason=result.reason or "",
                route="business",
            )
        return RouteDecision(
            agent=None, layer="embedding_llm", confidence=confidence, candidates=candidates,
            clarify=True, question=build_clarify_question(candidates),
            reason=f"low_confidence({confidence:.2f})", route="business",
        )

    async def _supervise(self, text: str, rule: RouteDecision | None) -> RouteDecision:
        # 召回只提供排序提示，不能限制跨域任务的领域集合（topK 可能漏掉小意图）。
        hits = []
        try:
            hits = await asyncio.wait_for(
                self.example_index.recall(text, top_k=self.top_k_examples), timeout=2.0)
        except Exception:
            log.warning("supervisor recall unavailable; using domain catalog")
        candidates = [a for a in AGENTS if a != "general_agent"]
        hints = list(dict.fromkeys([rule.agent] if rule else []))
        hints.extend(a for a in (str(h.get("agent")) for h in hits)
                     if a in candidates and a not in hints)
        domain_catalog = "\n".join(f"- {a}: {cfg.description}" for a, cfg in AGENTS.items())
        system = (
            "你是电商客服 Supervisor。一次结构化输出决定模式，不能回答或执行工具。"
            "读取整句，不能只处理第一个意图。闲聊/记录偏好走 no_business + single + general_agent。"
            "单领域咨询、复杂任务或明确单领域写操作走 single，选专业 Agent，由其原有安全门禁执行。"
            "多个领域的纯查询或有依赖的只读任务走 dag，tasks 必须覆盖所有需求；"
            "涉及多个领域且有任何写操作、信息不足、无法用下列已注册任务完成则 clarify，给出具体问题。"
            "不能把执行下单、领券、退款等操作悄悄替换成查询。"
            "DAG 最多8个任务，step_id 唯一，depends_on 列出全部前驱，独立任务可并发。"
            "参数只能来自用户原话或 bindings，不得猜 ID、金额、数量、售后类型。"
            "bindings 元素为 {arg,source,select}；不能同时在 args 填该参数。支持绑定："
            "cart_items / selected_cart_items：get_cart -> preview_order.items（全车/仅已勾选，按用户范围选择）；"
            "latest_order_no：list_my_orders 第一页第一项 -> get_order_detail/precheck_after_sale/list_my_after_sales.order_no；"
            "order_no：get_order_detail -> precheck_after_sale/list_my_after_sales.order_no；"
            "usable_coupon_ids：get_my_coupons(status=ok) -> preview_order.coupon_id，系统自动试算无券和各张券。"
            "购物车用已有券最划算：账户 get_cart 与优惠券 get_my_coupons(status=ok) 并行，"
            "订单 preview_order 依赖两者，用 bindings 填 items 和 coupon_id。结算试算不是下单。"
            "仅在用户明确问最近一笔时使用 latest_order_no；预检类型不明确则澄清。"
            "跨域 DAG 不填写 agent（或留空），confidence 表示整句理解的置信度。"
            f"\n领域：\n{domain_catalog}\n召回提示：{', '.join(hints)}"
            f"\n允许的 DAG 工具：\n{supervisor_task_catalog(self.approval_tools)}"
        )
        def clarify(reason, question=""):
            return RouteDecision(layer="supervisor", clarify=True, candidates=candidates,
                                 reason=reason, question=question or
                                 "请再具体说明您希望查询或办理哪些事项，我会逐项处理。")
        try:
            raw = await asyncio.wait_for(self.supervisor_llm.ainvoke([
                SystemMessage(content=system), HumanMessage(content=text),
            ]), timeout=self.llm_timeout_s)
            result = SupervisorRouteResult.model_validate(raw)
            if not self.confidence_threshold < result.confidence <= 1:
                return clarify("low_confidence", result.question)
            if result.mode == "clarify":
                return clarify("supervisor_clarify", result.question)
            if result.mode == "dag":
                if result.route != "business":
                    return clarify("invalid_route")
                validated = validate_dag(result.tasks, user_text=text,
                                         approval_tools=self.approval_tools)
                return RouteDecision(layer="supervisor", confidence=result.confidence,
                                     candidates=candidates, dag_tasks=validated)
            agent = "general_agent" if result.route == "no_business" else result.agent
            if result.tasks or (result.route == "business" and agent not in candidates):
                return clarify("invalid_single_route")
            return RouteDecision(agent=agent, layer="supervisor", confidence=result.confidence,
                                 candidates=candidates, route=result.route)
        except Exception as e:
            log.warning("supervisor plan rejected type=%s", type(e).__name__)
            return clarify("supervisor_invalid")

    async def _classify(self, user_text: str, candidates: list[tuple[str, float, str]]):
        lines = []
        for agent_id, score, example in candidates:
            cfg = AGENTS[agent_id]
            lines.append(
                f"- {agent_id}（{cfg.user_label}）：{cfg.description}；"
                f"召回相似表达：{example}（相似度 {score:.2f}）"
            )
        system = (
            "你是电商客服系统的意图路由器。先判断消息属于 business 还是 no_business，再做受限分类。\n"
            "route 判断规则：\n"
            "1. no_business：闲聊、问候、感谢、自我介绍、陈述个人信息/家庭/宠物/喜好/经历，"
            "或只是让系统“记录一下”，没有要求执行任何业务任务；输出 route=no_business、agent=general_agent。"
            "no_business 不受下方业务候选限制，即使候选里没有合适的业务 Agent，也必须判 no_business，"
            "不要为了凑业务分类而选择某个业务 Agent。\n"
            "2. business：用户明确要办理具体业务（找/推荐商品、看详情/评价/比较、查订单/订单操作、"
            "退款/退货/换货/售后、优惠券、购物车、收藏、收货地址等）；必须从下方业务候选 Agent 中选择一个 agent。\n"
            "业务分类规则：\n"
            "3. business 时只能输出候选列表中的 agent id，禁止输出列表之外的 Agent；若用户明确是业务请求"
            "但候选都不匹配或需求模糊，confidence 给低值（让系统向用户澄清）；\n"
            "4. no_business 时 confidence 表示你判断“非业务”的置信度，系统会直接进入 general_agent；\n"
            "5. confidence 是真实置信度（0~1）；这是分类任务，不回答用户、不调用工具、不规划任务、"
            "不推测事实；reason 只写简短内部依据，不输出给用户。\n\n"
            f"业务候选 Agent（topK）：\n" + ("\n".join(lines) if lines else "（无业务候选）")
        )
        return await self.classifier_llm.ainvoke([
            SystemMessage(content=system),
            HumanMessage(content=user_text),
        ])


def make_router_node(router):
    """构造图节点：调用三层 router；低置信/无召回/异常统一进入 clarify。"""

    async def route_node(state) -> dict:
        messages = state.get("messages") or []
        last = messages[-1] if messages else None
        content = getattr(last, "content", "") if last is not None else ""
        if isinstance(content, list):
            content = "".join(str(b.get("text", "")) if isinstance(b, dict) else str(b) for b in content)
        user_text = str(content or "").strip()
        started = monotonic()
        try:
            raw = await router.route(user_text)
            decision = raw if isinstance(raw, RouteDecision) else RouteDecision.model_validate(raw)
        except Exception as e:
            log.warning("intent router node failed, clarify: %r", e)
            decision = RouteDecision(
                agent=None, layer="router_error", confidence=0.0, candidates=[],
                clarify=True, question=build_clarify_question([], reason="router_error"),
                reason="router_error",
            )
        duration = monotonic() - started
        agent_id = decision.agent if decision.agent in AGENTS else None
        clarify = bool(decision.clarify or not agent_id)
        layer = str(decision.layer or "unknown")
        confidence = float(decision.confidence or 0.0)
        try:
            observability.record_intent_route(
                layer=layer, agent=agent_id or "none",
                outcome="clarify" if clarify else "route",
                confidence=confidence, duration_s=duration,
            )
        except Exception:
            pass
        base = {
            "agent": agent_id,
            "route_layer": layer,
            "route_confidence": confidence,
            "route_candidates": list(decision.candidates or []),
            "route_kind": decision.route,
            "failure_code": None,
        }
        if clarify:
            question = decision.question or build_clarify_question(list(decision.candidates or []))
            synthetic_intent = {
                "goal": "other",
                "normalized_query": "",
                "constraints": {
                    "category": None, "price_min": None, "price_max": None,
                    "scene": None, "attributes": [], "brand": None, "recipient": None,
                },
                "explicit_preferences": [],
                "references": [],
                "clarification": {"needed": True, "question": question, "missing": []},
                "confidence": confidence,
            }
            return {
                **base,
                "agent": None,
                "route_clarify_question": question,
                "intent": synthetic_intent,
                "phase": "route_clarify",
            }
        return {**base, "route_clarify_question": None, "phase": "routed"}

    return route_node


def route_after_router(state) -> str:
    if state.get("failure_code"):
        return "fallback"
    intent = state.get("intent") or {}
    if not state.get("agent") or (intent.get("clarification") or {}).get("needed"):
        return "clarify"
    return "parser"
