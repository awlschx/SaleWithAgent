# -*- coding: utf-8 -*-
"""三层意图路由自检：Agent 注册表/规则/embedding 召回/LLM 受限分类/clarify/图集成/Agent 工具权限。"""
import asyncio
import hashlib
import os
import shutil
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "scripts"))

from dotenv import load_dotenv  # noqa: E402

load_dotenv(ROOT / ".env")
os.environ.setdefault("DASHSCOPE_API_KEY", "test-dummy")

from langchain_core.messages import HumanMessage  # noqa: E402
from pymilvus import MilvusClient  # noqa: E402

from app.graph1.agents import AGENTS, ALL_AGENTS, GOAL_TO_AGENTS, build_agent_planner_policy  # noqa: E402
from app.graph1.graph import build_graph  # noqa: E402
from app.graph1.intent import Intent  # noqa: E402
from app.graph1.node import (  # noqa: E402
    TOOL_REGISTRY, _validate_and_normalize_plan, make_parser_node,
)
from app.graph1.plan import Plan, PlanStep  # noqa: E402
from app.graph1.router import (  # noqa: E402
    AgentRouteResult, IntentExampleIndex, IntentRouter, RouteDecision,
    build_clarify_question, load_rules, match_rule,
)
from app.graph1.ui_action_registry import enabled_specs, render_planner_action_catalog, render_planner_prompt  # noqa: E402
from app.prompts.system import PARSER_PROMPT  # noqa: E402


class FakeIndex:
    def __init__(self, hits=None, exc=None):
        self.hits = hits if hits is not None else []
        self.exc = exc
        self.calls = []

    async def recall(self, query, *, top_k=8):
        self.calls.append((query, top_k))
        if self.exc:
            raise self.exc
        return list(self.hits)


class FakeClassifier:
    def __init__(self, result=None, exc=None):
        self.result = result
        self.exc = exc
        self.calls = []

    async def ainvoke(self, messages):
        self.calls.append(messages)
        if self.exc:
            raise self.exc
        return self.result


class FakeRouter:
    def __init__(self, decision):
        self.decision = decision
        self.calls = []

    async def route(self, text):
        self.calls.append(text)
        return self.decision


class FakeStructured:
    def __init__(self, result):
        self.result = result
        self.calls = []

    async def ainvoke(self, messages):
        self.calls.append(messages)
        return self.result


class FakeResponder:
    def __init__(self):
        self.calls = []

    async def astream(self, messages):
        self.calls.append(messages)
        from langchain_core.messages import AIMessageChunk
        yield AIMessageChunk(content="好的")


class FakeFocusStore:
    async def __call__(self, conversation_id, new_focus):
        return True


def check_registry_and_rules():
    all_goals = {"search", "detail", "review", "compare", "followup", "chitchat", "other",
                 "order", "coupon", "preview", "cart", "favorite", "address", "after_sale"}
    covered = set(GOAL_TO_AGENTS)
    assert covered == all_goals, (covered, covered ^ all_goals)
    action_ids = {s.action for s in enabled_specs()}
    for cfg in ALL_AGENTS:
        assert cfg.examples and cfg.label and cfg.user_label
        assert cfg.parser_addon and cfg.planner_addon and cfg.responder_addon
        assert cfg.allowed_tools <= set(TOOL_REGISTRY), (cfg.agent_id, cfg.allowed_tools - set(TOOL_REGISTRY))
        assert cfg.allowed_actions <= action_ids, (cfg.agent_id, cfg.allowed_actions - action_ids)
        assert set(cfg.tool_args) == set(cfg.allowed_tools), \
            (cfg.agent_id, set(cfg.tool_args) ^ set(cfg.allowed_tools))
        assert "当前 Agent" in build_agent_planner_policy(cfg)
    assert "order_cancel" in AGENTS["order_agent"].allowed_actions
    assert "order_receive" in AGENTS["order_agent"].allowed_actions
    assert "address_delete" in AGENTS["account_agent"].allowed_actions

    rules = load_rules()
    cases = {
        "取消订单": "order_agent",
        "确认收货": "order_agent",
        "我的订单能退吗": "after_sale_agent",
        "我要申请退款": "after_sale_agent",
        "我的订单什么时候发货": "order_agent",
        "查我的订单": "order_agent",
        "我的优惠券": "coupon_agent",
        "帮我领一张券": "coupon_agent",
        "这单用券后多少钱": "order_agent",
        "我的购物车": "account_agent",
        "我的收货地址": "account_agent",
        "帮我改一下收货地址": "account_agent",
        "你好": "general_agent",
        "帮我找一款送妈妈的礼物": "shopping_agent",
    }
    for text, expected in cases.items():
        d = match_rule(text, rules)
        assert d is not None and d.agent == expected and d.layer == "rule" and d.confidence == 1.0, (text, d)
    assert match_rule("今天天气不错但我想随便看看", rules) is None
    print("OK 路由 Agent 注册表/全 goal 覆盖/规则优先级（订单写操作归订单、地址账户归账户）")


def check_router_layers():
    # L1 命中：不调用 embedding/LLM
    idx = FakeIndex([{"agent": "general_agent", "score": 0.9, "example": "你好"}])
    clf = FakeClassifier(AgentRouteResult(route="business", agent="general_agent", confidence=0.99))
    router = IntentRouter(classifier_llm=clf, example_index=idx)
    d = asyncio.run(router.route("取消订单"))
    assert d.agent == "order_agent" and d.layer == "rule" and d.rule_id
    assert idx.calls == [] and clf.calls == []

    # L2 无召回：直接 clarify，不调用 L3
    idx = FakeIndex([])
    clf = FakeClassifier(AgentRouteResult(route="business", agent="order_agent", confidence=0.99))
    router = IntentRouter(classifier_llm=clf, example_index=idx)
    d = asyncio.run(router.route("我买的东西到哪了"))
    assert d.agent is None and d.clarify is True and d.layer == "embedding"
    assert "没太听明白" in d.question
    assert clf.calls == [], "没有 embedding 召回不得调用 LLM，直接 clarify"

    # L2 异常：直接 clarify
    idx = FakeIndex(exc=RuntimeError("milvus down"))
    clf = FakeClassifier(AgentRouteResult(route="business", agent="order_agent", confidence=0.99))
    router = IntentRouter(classifier_llm=clf, example_index=idx)
    d = asyncio.run(router.route("我买的东西到哪了"))
    assert d.agent is None and d.clarify and d.layer == "embedding"
    assert clf.calls == []
    # 根因修复：进入 L3 后，非业务消息不再受 topK 业务候选限制
    non_business_hits = [
        {"agent": "order_agent", "score": 0.85, "example": "查订单"},
        {"agent": "shopping_agent", "score": 0.80, "example": "找礼物"},
        {"agent": "general_agent", "score": 0.70, "example": "你好"},
    ]
    idx = FakeIndex(non_business_hits)
    clf = FakeClassifier(AgentRouteResult(
        route="no_business", agent="general_agent", confidence=0.3, reason="用户陈述养狗，无业务请求"))
    router = IntentRouter(classifier_llm=clf, example_index=idx)
    d = asyncio.run(router.route("我家养有一条拉布拉多犬"))
    assert d.agent == "general_agent" and d.route == "no_business", d
    assert d.clarify is False, "no_business 必须直接进入 general_agent，不因 confidence 低而 clarify"
    assert d.candidates == ["order_agent", "shopping_agent"], \
        "业务候选不得混入 general_agent；no_business 不依赖候选"
    system_prompt = clf.calls[0][0].content
    assert "route=no_business" in system_prompt and "business" in system_prompt

    # L2 topK 去重 → 候选 Agent 最多 3 个；L3 高置信度 >0.80 路由
    hits = [
        {"agent": "order_agent", "score": 0.91, "example": "订单到哪了"},
        {"agent": "order_agent", "score": 0.88, "example": "我的快递"},
        {"agent": "after_sale_agent", "score": 0.80, "example": "退款进度"},
        {"agent": "account_agent", "score": 0.70, "example": "地址"},
        {"agent": "general_agent", "score": 0.60, "example": "你好"},
    ]
    idx = FakeIndex(hits)
    clf = FakeClassifier(AgentRouteResult(route="business", agent="order_agent", confidence=0.81, reason="订单物流"))
    router = IntentRouter(classifier_llm=clf, example_index=idx, top_k_examples=8, max_candidates=3)
    d = asyncio.run(router.route("我买的东西到哪了"))
    assert d.agent == "order_agent" and d.layer == "embedding_llm" and not d.clarify
    assert d.confidence == 0.81
    assert idx.calls and idx.calls[0][1] == 8
    assert d.candidates == ["order_agent", "after_sale_agent", "account_agent"], d.candidates
    system_prompt = clf.calls[0][0].content
    candidate_block = system_prompt.split("业务候选 Agent（topK）：", 1)[1]
    assert "order_agent" in candidate_block and "general_agent" not in candidate_block, \
        "L3 只能看到 L2 top 候选 Agent"

    # 阈值边界：0.80 不满足“大于 80%” → clarify，并给出候选让用户选
    idx = FakeIndex(hits)
    clf = FakeClassifier(AgentRouteResult(route="business", agent="order_agent", confidence=0.80))
    router = IntentRouter(classifier_llm=clf, example_index=idx)
    d = asyncio.run(router.route("我买的东西到哪了"))
    assert d.agent is None and d.clarify and d.layer == "embedding_llm"
    assert "您是想办理以下哪一类" in d.question and "1. " in d.question

    # L3 低置信度 / agent 越界 / LLM 异常：全部 clarify，不进入任何 Agent
    for result, exc in (
        (AgentRouteResult(route="business", agent="order_agent", confidence=0.79), None),
        (AgentRouteResult(route="business", agent="shopping_agent", confidence=0.99), None),
        (None, RuntimeError("llm down")),
    ):
        idx = FakeIndex(hits)
        clf = FakeClassifier(result=result, exc=exc)
        router = IntentRouter(classifier_llm=clf, example_index=idx)
        d = asyncio.run(router.route("我买的东西到哪了"))
        assert d.agent is None and d.clarify is True, d
        assert "您是想办理以下哪一类" in d.question

    assert "查商品" in build_clarify_question([], reason="no_recall")
    print("OK 三层路由：L1 命中短路 / L2 无召回直接 clarify / L3 仅 topK 候选且 >0.80 才路由 / 低置信 clarify")


def check_embedding_index_temp_milvus():
    tmpdir = tempfile.mkdtemp(prefix="intent_examples_")
    db_path = os.path.join(tmpdir, "milvus.db")
    client = MilvusClient(uri=db_path)

    class FakeEmbed:
        async def aembed_documents(self, texts):
            return [self._vec(t) for t in texts]

        async def aembed_query(self, text):
            return self._vec(text)

        def _vec(self, text):
            vec = [0.0] * 1024
            for ch in str(text):
                vec[ord(ch) % 1024] += 1.0
            norm = sum(x * x for x in vec) ** 0.5 or 1.0
            return [x / norm for x in vec]

    index = IntentExampleIndex(
        embed_model=FakeEmbed(), milvus_getter=lambda: client,
        examples_by_agent={
            "shopping_agent": ("推荐一款耳机", "帮我找礼物"),
            "order_agent": ("查我的订单", "取消订单"),
            "after_sale_agent": ("退款进度", "申请售后"),
        },
    )
    try:
        asyncio.run(index.ensure_seeded())
        hits = asyncio.run(index.recall("查我的订单", top_k=3))
        assert hits and hits[0]["agent"] == "order_agent", hits
        hits2 = asyncio.run(index.recall("退款进度", top_k=3))
        assert hits2 and hits2[0]["agent"] == "after_sale_agent", hits2
        # 已存在索引再次 ensure 不重复写入
        asyncio.run(index.ensure_seeded())
        stats = client.get_collection_stats("intent_examples")
        assert int(stats.get("row_count", 0)) == 6, stats
    finally:
        client.close()
        shutil.rmtree(tmpdir, ignore_errors=True)
    print("OK 意图示例 Milvus Lite 索引：建集合/seed/向量召回/幂等")


def check_graph_integration_and_agent_permissions():
    # router clarify：不进入 parser/planner，直接输出可选择的澄清问题
    decision = RouteDecision(
        agent=None, layer="embedding_llm", confidence=0.4,
        candidates=["order_agent", "after_sale_agent"], clarify=True,
        question=build_clarify_question(["order_agent", "after_sale_agent"]),
    )
    router = FakeRouter(decision)
    parser = FakeStructured(Intent(goal="order", normalized_query=""))
    planner = FakeStructured(Plan(steps=[]))
    responder = FakeResponder()
    graph = build_graph(parser_llm=parser, planner_llm=planner, responder_llm=responder,
                        focus_store=FakeFocusStore(), router=router)
    out = asyncio.run(graph.ainvoke(
        {"messages": [HumanMessage(content="我那个东西怎么办")]},
        context={"turn_id": 1, "conversation_id": 7, "deadline": 0.0},
    ))
    assert out["final_status"] == "CLARIFIED", out
    assert out["agent"] is None and out["route_layer"] == "embedding_llm"
    assert out["route_candidates"] == ["order_agent", "after_sale_agent"]
    assert "您是想办理以下哪一类" in out["messages"][-1].content
    assert parser.calls == [] and planner.calls == []

    # Agent 独立 prompt：parser 被路由到订单 Agent 时注入独立 prompt
    parser_llm = FakeStructured(Intent(goal="order", normalized_query="我的订单"))
    parser_node = make_parser_node(parser_llm)
    result = asyncio.run(parser_node({
        "messages": [HumanMessage(content="查我的订单")], "agent": "order_agent",
    }))
    assert result["intent"]["goal"] == "order"
    prompt = parser_llm.calls[0][0].content
    assert prompt.startswith(PARSER_PROMPT[:40])
    assert "当前路由 Agent：订单 Agent" in prompt

    # Agent 独立工具/卡片配置：planner prompt 按 Agent 裁剪
    order_prompt = render_planner_prompt(
        allowed_actions=AGENTS["order_agent"].allowed_actions,
        allowed_tools=AGENTS["order_agent"].allowed_tools,
    )
    assert "order_cancel" in order_prompt and "order_receive" in order_prompt
    assert "coupon_claim" not in order_prompt and "address_delete" not in order_prompt
    assert "- search_products:" not in order_prompt and "- list_my_orders:" in order_prompt
    account_catalog = render_planner_action_catalog(AGENTS["account_agent"].allowed_actions)
    assert "address_delete" in account_catalog and "order_cancel" not in account_catalog

    # 核心安全：即使模型越权，校验层按 Agent allowed_tools/allowed_actions 拒绝
    plan = Plan(steps=[PlanStep(step_id="s1", tool="search_products", args={"query": "耳机"})])
    try:
        _validate_and_normalize_plan(plan, {"goal": "order"}, None,
                                     allowed_tools=AGENTS["order_agent"].allowed_tools)
        raise AssertionError("越权工具必须被拒绝")
    except ValueError as e:
        assert "不允许使用工具" in str(e), e
    # 第二阶段：工具参数裁剪硬拒绝（未知参数不能被静默忽略）
    bad_arg_plan = Plan(steps=[PlanStep(step_id="s1", tool="list_my_orders", args={"unknown_arg": 1})])
    try:
        _validate_and_normalize_plan(
            bad_arg_plan, {"goal": "order"}, None,
            allowed_tools=AGENTS["order_agent"].allowed_tools,
            allowed_args=AGENTS["order_agent"].tool_args,
        )
        raise AssertionError("越权工具参数必须被拒绝")
    except ValueError as e:
        assert "不允许使用工具参数" in str(e), e

    # 图路径：订单 Agent + planner 尝试越权工具 → fallback，不执行工具
    router = FakeRouter(RouteDecision(agent="order_agent", layer="rule", confidence=1.0,
                                      candidates=["order_agent"]))
    parser = FakeStructured(Intent(goal="order", normalized_query="查订单"))
    planner = FakeStructured(plan)
    responder = FakeResponder()
    graph = build_graph(parser_llm=parser, planner_llm=planner, responder_llm=responder,
                        focus_store=FakeFocusStore(), router=router)
    out = asyncio.run(graph.ainvoke(
        {"messages": [HumanMessage(content="查订单")]},
        context={"turn_id": 1, "conversation_id": 7, "deadline": 0.0},
    ))
    assert out["final_status"] == "FAILED", out
    assert planner.calls and "当前 Agent：订单" in planner.calls[0][0].content
    print("OK 图集成：clarify 不进 parser/planner；Agent 独立 prompt/工具/卡片配置；越权工具在验证层拒绝")


def main():
    check_registry_and_rules()
    check_router_layers()
    check_embedding_index_temp_milvus()
    check_graph_integration_and_agent_permissions()
    print("三层意图路由自检全部通过")


if __name__ == "__main__":
    main()
