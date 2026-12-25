# AGENTS.md — 深星空（SalesWithAgent）AI 接手主入口

> 目标：任何 AI（Claude Code / Codex / Antigravity / Cursor 等）打开本仓库，阅读本文件与 `docs/knowledge-base/` 后可在 1 分钟内无痛开展开发、排障或评审。

## 1. 项目一句话定位与双栈技术底座

**深星空（SalesWithAgent）** 是一个单仓全栈电商与多 Agent 智能客服平台，由三部分组成：

| 层 | 路径 | 技术栈 | 默认端口 / 职责 |
|---|---|---|---|
| 业务后端 + 网关 | `src/main/java/com/chx/saleswithagent/` | **Spring Boot 4.0.9 / Java 21** + MySQL + Redis + Kafka（可选）+ Elasticsearch（可选） | `8080`；JWT/管理员 RBAC 鉴权、商品/订单/秒杀/售后/画像/Outbox、暴露 `/internal/**` 供 Python 回调、SSE 透传与落库 |
| 多 Agent 服务 | `agent-service/` | **Python FastAPI + LangGraph (`app/graph1/`)** + LangChain OpenAI（DashScope 兼容）+ Milvus Lite + Postgres Checkpointer | `8000`；三层意图路由（L1 规则 / L2 Embedding / L3 受限分类）、6 个独立子 Agent、HITL 审批门、政策 RAG 与防幻觉门禁 |
| 前台 & 管理后台 | `src/main/resources/static/` | **原生 HTML/CSS + Vue 3 全局构建（无打包）** | 同源挂载于 Java `8080`（前台 `index.html`，后台 `admin/index.html`） |

---

## 2. 必读铁律与防踩坑清单（Hard Rules）

1. **禁止 Python 直连业务库 / 禁止绕过写门禁**
   - Python **严禁**直连 MySQL 读写业务表，所有业务查询与写操作必须走 Java `/internal/**`。
   - Agent 写能力分三级：Tier A（低风险直写）、Tier B（中风险 HITL 二次确认）、Tier C（高风险如支付/下单/确认收货/秒杀仅发 `ui_handoff` 跳转卡片）。
   - 所有 Agent 写动作必须经过 `app/graph1/ui_action_requests.py` 显式意图门禁 + `ui_action_gates.py` 只读 evidence 门禁（Tier B 额外走 HITL 审批门 + `approvalId` 绑定），最终携 `Idempotency-Key` 调用 Java `POST /internal/agent/writes/{action}`。
2. **跨语言鉴权 fail-closed 与 `X-User-Id` 会话归属契约**
   - Java ↔ Python 双向内部接口统一使用 `X-Internal-Token`（环境变量 `INTERNAL_TOKEN`），两侧均严格 **fail-closed**（Java `InternalTokenService` 未配置返回拒绝；Python `app/routes/auth.py::verify_internal_token` 未配置返回 `503`，缺头或错误返回 `401`）。
   - Python 仅 `GET /health` 为匿名存活探针；`/agent/chat`、`/agent/chat/stream`、`/internal/**`、`/metrics`、`/health/alerts`、`/health/policy-index` 全部强制校验 `X-Internal-Token`。
   - Python 回调 Java `/internal/**` 必须携带合法非负整数 `X-User-Id`（`0` 仅允许系统全量拉取商品 `/internal/products/all`，**禁止**用于用户数据或会话接口）；`/internal/conversations/{id}/context` 在 `PythonAgentInterceptor` 与 `InternalController` 做双重会话归属校验（非本人 `403`，不存在 `404`）。
3. **只改现役 `agent-service/app/graph1/`，别误改遗留 `app/graph.py`**
   - 线上主链路 `POST /agent/chat/stream` 走 `app/graph1/runtime.py` → `dispatcher.py` → `router.py` → 6 个独立子 Agent 子图（`conversation:{cid}:agent:{agent_id}`）。
   - `agent-service/app/graph.py` 仅为 9 行单 Agent 旧入口（仅被遗留同步路由 `app/routes/chat.py` 引用），新增能力、工具、安全门禁不要往旧图堆砌。
4. **售后政策三方同步与防幻觉硬门禁**
   - 订单级售后资格唯一事实源是 Java `src/main/resources/after-sale/after-sale-rules.json`（由 `AfterSaleRuleMetadataService` 加载并驱动 `/internal/aftersales/precheck`）。
   - 修改售后政策必须同步更新：`agent-service/app/policies/after_sale_policy.yaml`、`src/main/resources/after-sale/after-sale-rules.json`、`src/main/resources/application.yaml`（`app.after-sale.policy-version`）、`AfterSaleServiceImpl.java` 默认 `@Value`，并跑通 `ci_policy_gate.py`。
   - 流式正文**有意不逐 token 发给前端**：必须等 `verify_answer`（含 `after_sale_answer_guard.py` / `ui_action_answer_guard.py`）通过后在 `done` 帧一次性下发；进度靠 `tool` / `progress` / 心跳帧实时推送。
5. **Milvus Lite 单进程文件锁限制**
   - `agent-service/data/milvus.db` 使用本地 Milvus Lite，同一时刻只能被一个进程持有文件锁。
   - 运行 `scripts/eval.py`、`python -m app.create_product_milvus` 或 `scripts/policy_release.py --build-index` 前，**必须先停止**占用文件的 `uvicorn` 进程。
6. **超时与配置陷阱**
   - 真实超时层级：Python 整轮预算 `TURN_BUDGET_S=45s` < Java 同步读超时 `60s` < 客服任务租约 `90s`（流式每 `20s` 续租，Java SSE 空闲超时 `45s`，Python 心跳 `15s`）。忽略 `WebMvcConfig.java`、`PythonAgentStream.java` 中残留的 `300s`/`180s` 过时注释。
   - `app.jwt.ttl-seconds` 单位是**秒**（默认 `7200`，即 2 小时），环境变量为 `JWT_TTL_SECONDS`。
7. **工作区安全与密钥卫生**
   - 严禁向仓库任何文件写入真实密钥、数据库/Redis 口令、API Key 或 JWT；只写环境变量名或占位符（模板见 `.env.example` 与 `agent-service/.env.example`）。
   - 当前工作区存在大量未提交的业务稳定性改造与 P0 修复，**严禁**在未获明确许可时执行 `git reset`、`git checkout --`、`git restore`、`git clean` 等破坏性命令，也不要擅自 `git commit` / `git push`。

---

## 3. 关键代码落点与多 Agent 分工速查

- **Java 关键入口（`src/main/java/com/chx/saleswithagent/`）**：
  - 路由与鉴权：`Config/WebMvcConfig.java`、`Interceptor/{Jwt,Admin,PythonAgent}Interceptor`、`Security/{JwtTokenService,InternalTokenService}.java`
  - 客服与 Agent 桥接：`Controller/SupportController.java`、`Service/Impl/{SupportServiceImpl,AgentTurnRecoveryService}.java`、`Agent/{PythonAgentStream,PythonAgentReply}.java`
  - Python 内部回调域：`Agent/AgentController/Internal{Controller,AfterSaleController,AgentWriteController,ProfileController}.java`、`Agent/AgentService/{InternalQueryService,InternalWriteService,SemanticMemoryClient}.java`
  - 稳定性与事务：`Outbox/{OutboxRelay,KafkaDltAuditListener}.java`、`Service/SeckillCircuitBreaker.java`、`Mq/SeckillCircuitMonitor.java`、`Service/Impl/{FailureRecoveryServiceImpl,UserMemoryVectorSyncService}.java`
  - 售后规则唯一事实源：`src/main/resources/after-sale/after-sale-rules.json`（由 `AfterSaleRuleMetadataService` 加载）
- **Python 现役入口（`agent-service/app/`）**：
  - 主链路：`main.py` → `routes/stream.py` → `graph1/runtime.py` → `graph1/dispatcher.py` → `graph1/router.py`（L1 规则 `intent_rules.yaml` / L2 Milvus `intent_examples` / L3 受限分类）→ `graph1/graph.py` + `node.py`
  - 6 个独立子 Agent（`graph1/agents.py`，各自独立 checkpoint thread `conversation:{cid}:agent:{agent_id}`）：
    `shopping_agent`（导购/评价）、`order_agent`（订单/试算/取消收货）、`after_sale_agent`（政策/预检/售后单）、`coupon_agent`（查券/领券）、`account_agent`（购物车/收藏/地址）、`general_agent`（闲聊/举报反馈）
  - 安全与写门禁：`routes/auth.py`（入站 fail-closed）、`graph1/ui_action_registry.py`（Tier A 直写 8 项 / Tier B HITL 8 项 / Tier C `ui_handoff` 12 项）、`graph1/ui_action_requests.py`、`graph1/ui_action_gates.py`、`graph1/ui_action_writes.py`、`graph1/after_sale_answer_guard.py`、`graph1/ui_action_answer_guard.py`
  - 基础设施：`tools.py`（16 个只读工具 + 写桥接）、`turn_budget.py`（45s 预算）、`observability.py`、`trace_context.py`（`X-Request-Id`）、`semantic_memory.py`、`milvus.py`
- **前端静态资源（`src/main/resources/static/`）**：
  - 商城前台：`index.html` + `js/{api,store,router,app,data}.js` + `js/components/*.js`（客服 SSE 与 HITL 见 `SupportView.js`）
  - 管理后台：`admin/index.html` + `admin/{api,app}.js` + `admin/components/*.js`（死信故障恢复见 `failures.js`，对账见 `reconcile.js`）

---

## 4. 高频编译 / 测试 / 门禁速查命令（Windows PowerShell）

> Java 测试会自动加载 `src/test/resources/application.properties`（内置测试占位密钥并关闭后台巡检），无需真实生产密钥即可跑离线单测。

```powershell
# 1. Java 编译与纯离线 P0 安全单测
.\mvnw.cmd -DskipTests test-compile
.\mvnw.cmd test "-Dtest=SecurityP0Test,PythonAgentStreamTest,SeckillCircuitBreakerTest,UserMemoryVectorSyncTest,AfterSaleRuleMetadataServiceTest"

# 2. Python 入站鉴权、图编排、写门禁、超时与语义记忆离线单测（在仓库根目录执行）
& agent-service\.venv\Scripts\python.exe agent-service\scripts\test_internal_auth.py
& agent-service\.venv\Scripts\python.exe agent-service\scripts\test_graph1.py
& agent-service\.venv\Scripts\python.exe agent-service\scripts\test_agent_subgraphs.py
& agent-service\.venv\Scripts\python.exe agent-service\scripts\test_ui_action_writes.py
& agent-service\.venv\Scripts\python.exe agent-service\scripts\test_budget_timeout.py
& agent-service\.venv\Scripts\python.exe agent-service\scripts\test_after_sale_policy.py
& agent-service\.venv\Scripts\python.exe agent-service\scripts\test_observability.py

# 3. 售后政策治理 CI 等价门禁（须在 agent-service 目录下执行，校验版本同步+规则对齐+冲突+28例回归）
Push-Location agent-service
& .\.venv\Scripts\python.exe scripts\ci_policy_gate.py --java-root ..
Pop-Location

# 4. 前端 SSE 与秒杀逻辑离线检查（Node.js，无需浏览器）
node agent-service\scripts\test_frontend_sse.cjs
node agent-service\scripts\test_frontend_seckill.cjs
```

---

## 5. 深度知识库导航（按需直达）

| 文档 | 内容与适用场景 |
|---|---|
| [docs/knowledge-base/INDEX.md](docs/knowledge-base/INDEX.md) | 总目录、仓库**既有历史文档地图（含权威/过时标注）**、知识库同步维护约定 |
| [docs/knowledge-base/01-architecture-and-code-map.md](docs/knowledge-base/01-architecture-and-code-map.md) | 端到端请求数据流、Java 核心包/类速查、Python `agent-service` 模块地图、前端静态组件清单 |
| [docs/knowledge-base/02-contracts-and-gotchas.md](docs/knowledge-base/02-contracts-and-gotchas.md) | Java ↔ Python 内部端点契约、安全不变量、HITL 状态机、售后防幻觉门禁、政策对齐与易踩坑清单 |
| [docs/knowledge-base/03-dev-test-and-ops.md](docs/knowledge-base/03-dev-test-and-ops.md) | 环境变量全表、本地启动前置、完整测试/压测/评测脚本清单、可观测性端点与排障指引 |
| [docs/knowledge-base/04-handover-status-and-roadmap.md](docs/knowledge-base/04-handover-status-and-roadmap.md) | 当前工作区未提交变更分组快照（P0 修复 vs 业务稳定性演进）与 P1/P2 路线图落地指引 |
