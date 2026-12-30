# 01 · 全栈架构与核心代码地图

> 面向需要快速定位文件、理解跨语言调用链路与模块边界的开发者和 AI。
> 跨服务安全契约、超时层级与易踩坑细节见 [02-contracts-and-gotchas.md](02-contracts-and-gotchas.md)。

---

## 1. 客服对话主链路全栈数据流（SSE 流式主路径）

线上客服主路径走 **Java 网关 SSE 透传 + Python `app/graph1/` 多 Agent 编排**（同步路径 `POST /api/support/conversations/{id}/messages` → `PythonAgentReply` → `app/routes/chat.py` 仅作历史兼容保留）。

```mermaid
flowchart TD
    UI["浏览器 Vue 3<br/>SupportView.js + api.js::streamSupportMessage"]
    SC["Java SupportController<br/>POST /api/support/conversations/{id}/messages/stream"]
    SS["SupportServiceImpl + SupportRepository<br/>beginTurn: 会话行锁 + 幂等 + 创建任务租约 + 绑定 approvalId"]
    PAS["PythonAgentStream<br/>HTTP/1.1 转发 /agent/chat/stream<br/>带 X-Internal-Token + X-Request-Id<br/>45s 空闲看门狗 + 每 20s 续租"]
    STR["Python app/routes/stream.py<br/>verify_internal_token + TraceIdMiddleware<br/>取历史/焦点/画像/语义记忆 + 建立绝对 deadline(45s)"]
    DISP["app/graph1/dispatcher.py<br/>AgentDispatcher.resolve_run"]
    HITL["挂起 HITL interrupt?<br/>Command(resume=user_message)"]
    RTR["app/graph1/router.py<br/>L1 规则 → L2 Embedding(Milvus) → L3 LLM 受限分类"]
    CL["clarify_graph<br/>低置信/无召回直接澄清"]
    SUB["6 个独立子 Agent 子图<br/>thread = conversation:{cid}:agent:{agent_id}<br/>prepare→parser→planner→approval→executor→verify_evidence"]
    JAVA_INT["Java /internal/**<br/>PythonAgentInterceptor 验 Token + X-User-Id + 会话归属<br/>只读查询 / 售后 precheck / 写桥接 /internal/agent/writes/{action}"]
    WRITE["写路径 (Tier A 直写 / Tier B HITL 审批)<br/>action_approval_prompt/wait → write_executor"]
    RESP["responder → verify_answer<br/>after_sale_answer_guard + ui_action_answer_guard + 编造守卫"]
    FIN["finalize<br/>Redis CAS 落焦点 + 异步写语义记忆"]
    DONE["done 帧一次性下发校验后正文<br/>Java completeTurn(fencing) 落库 + 发 persisted → done"]

    UI -->|"JWT Bearer + Idempotency-Key + approvalId?"| SC
    SC --> SS --> PAS --> STR --> DISP
    DISP -->|"有挂起中断"| HITL --> SUB
    DISP -->|"无挂起中断"| RTR
    RTR -->|"clarify"| CL --> FIN
    RTR -->|"命中 Agent"| SUB
    SUB -->|"只读工具回调"| JAVA_INT
    JAVA_INT --> SUB
    SUB -->|"通过意图+证据门禁"| WRITE -->|"Idempotency-Key"| JAVA_INT
    WRITE --> RESP
    SUB -->|"纯问答/只读"| RESP
    RESP --> FIN --> DONE --> UI
```

**关键链路要点**：
- **进度实时、正文后发**：执行期间实时推送 `meta`（Java）、`start` / `tool` / `progress` / `: ping`（Python），最终正文必须通过 `verify_answer` 硬校验后才在 `done` 帧一次性输出；Java 收到 `done` 后先用 fencing token 落库并发送 `persisted`，再原样转发 `done`。
- **同会话串行、跨会话并行**：`SupportRepository.beginTurn` 通过会话行锁与活动任务表 `agent_turn_tasks` 拒绝同会话并发重叠消息；进程异常中断后由 `AgentTurnRecoveryService` 回收过期租约（对已进入写阶段的任务不盲目重放，而是查 `agent_write_requests` 并转 `NEEDS_REVIEW`）。

---

## 2. Java 后端核心包与关键类速查

根目录：`src/main/java/com/chx/saleswithagent/`（主入口 `SalesWIthAgentApplication.java`，启用 `@EnableScheduling`）。

| 包 / 子模块 | 核心类 | 职责速查 |
|---|---|---|
| `Config/` | `WebMvcConfig`, `SeckillKafkaConfig`, `PasswordConfig` | 注册 3 个拦截器路由边界（`/api/**` 用户 JWT、`/api/admin/**` 管理员 JWT、`/internal/**` 内部 Token）；配置异步超时与 Kafka/密码加密 |
| `Interceptor/` | `JwtAuthenticationInterceptor`, `AdminAuthenticationInterceptor`, `PythonAgentInterceptor` | 分别校验用户 JWT（含 Redis 黑名单）、管理员 `typ=ADMIN` JWT、Python 内部 `X-Internal-Token` + `X-User-Id` + 会话归属 |
| `Security/` | `JwtTokenService`, `InternalTokenService`, `AdminPermission`, `AdminPermissionChecker`, `RequireAdminPermission` | 用户/管理员 JWT 签发与黑名单（`app.jwt.ttl-seconds`）；内部共享密钥 fail-closed 常量时间比对；四类管理员 RBAC 权限校验 |
| `Common/` | `TraceIdFilter`, `TraceContext`, `UserContext`, `BizException`, `GlobalExceptionHandler`, `SeckillRedisKeys` | `X-Request-Id` MDC 全链路透传与跨线程作用域；ThreadLocal 用户上下文；统一异常处理与秒杀 Redis Key 命名 |
| `Agent/` | `PythonAgentStream`, `PythonAgentReply`, `HProductsRetriever`, `Reply` | SSE 透传客户端（HTTP/1.1、空闲超时 watchdog、租约续租、审批卡片清理、`persisted` 落库）；同步回退客户端（60s 读超时） |
| `Agent/AgentController/` | `InternalController`, `InternalAfterSaleController`, `InternalAgentWriteController`, `InternalProfileController` | 暴露 `/internal/**` 供 Python 回调：商品搜索/回表/详情/评价、会话上下文、订单/券/购物车/收藏/地址只读查询、售后元数据与 precheck、分级写桥接、画像与语义记忆 |
| `Agent/AgentService/` | `InternalQueryService`, `InternalWriteService`, `ProductSearchService`, `SemanticMemoryClient` | 内部只读聚合与手机号脱敏；16 个白名单写动作事务幂等执行（`agent_write_requests`）；ES/MySQL 商品检索；Java→Python 语义记忆向量补齐与清理客户端 |
| `Controller/` | `SupportController`, `SeckillController`, `SeckillPaymentController`, `AfterSaleController`, `OrdersController`, `ProductsController`, `AdminFailureController`, `Admin*Controller` | 面向前台 `/api/**` 与管理端 `/api/admin/**` 的业务入口；其中 `SeckillPaymentController` 走独立 `X-Payment-Token` fail-closed 校验；`AdminFailureController` 负责死信查询/一致性核对/重放审计 |
| `Service/` & `Service/Impl/` | `SupportServiceImpl`, `AgentTurnRecoveryService`, `AfterSaleServiceImpl`, `AfterSaleRuleMetadataService`, `SeckillCircuitBreaker`, `SeckillAdmissionServiceImpl`, `UserMemoryVectorSyncService`, `FailureRecoveryServiceImpl` | 客服轮次编排与崩溃恢复；售后规则元数据引擎（加载 `src/main/resources/after-sale/after-sale-rules.json`）；秒杀动态熔断状态机；语义记忆向量异步重试；死信一致性检查与人工重放 |
| `Outbox/` | `OutboxRelay`, `OutboxRepository`, `OutboxPublisher` (`InProcess*` / `Kafka*`), `OutboxMessageDispatcher`, `KafkaDltAuditListener`, `KafkaOutboxConfig`, `*Consumer` | 事务发件箱（支持 `in-process` 与 `kafka` 两种 `app.outbox.mode`）；带 `lease_token` 批量续租与 fencing；`consume_log` 消费幂等；Kafka DLT 监听落 `dead_letter_event` |
| `Mq/` & `Scheduler/` | `SeckillCircuitMonitor`, `SeckillKafkaLagInspector`, `SeckillStreamRelay`, `SeckillSystemFailureHandler`, `SeckillReleaseScheduler`, `SeckillMaintenanceScheduler`, `SeckillAlertScheduler` | 秒杀 Kafka 模式独立熔断探测线程；Redis Stream→Kafka 中继；超时释放/卡单清扫/对账隔离/飞书告警巡检 |
| `Repository/` | `SupportRepository`, `OrdersRepository`, `AgentWriteRepository`, `FailureEventRepository`, `UserMemoryRepository`, `SeckillOrderRepository` 等 | 基于 `JdbcTemplate` 的 SQL 数据访问层（交易原子扣库存、行锁、幂等键、任务租约状态机） |
| `Search/` | ES 检索客户端与投影同步 | Elasticsearch 8.17 拼音索引（`products_search_v3`），短超时+冷却期自动降级 MySQL `LIKE` |

**重要非代码资源**：
- `src/main/resources/application.yaml`：全量后端配置与环境变量映射。
- `src/main/resources/after-sale/after-sale-rules.json`：订单级售后资格唯一事实源。
- `src/test/resources/application.properties`：自动化测试专用配置（内置测试占位密钥、禁用定时巡检）。

---

## 3. Python `agent-service` 目录与核心模块速查

根目录：`agent-service/`。

### 3.1 现役多 Agent 主线（`app/graph1/`） vs 历史遗留（`app/graph.py`）

> ⚠️ **严禁改错图**：
> - **现役主线**：`app/graph1/` 全目录，服务 `POST /agent/chat/stream`（主入口 `app/graph1/runtime.py` + `dispatcher.py`）。
> - **历史遗留**：`app/graph.py`（仅 9 行，封装 `create_agent` + 3 个旧商品只读工具），仅被未迁移的同步端点 `app/routes/chat.py` 引用，列入 P2 归档清理项。

### 3.2 `app/graph1/` 现役核心模块

| 文件 | 职责边界 |
|---|---|
| `runtime.py` | 进程级单例装配：初始化 `AsyncPostgresSaver`（未配 `CHECKPOINT_DB_URL` 时非生产降级 `InMemorySaver`）、`IntentRouter`、6 个子 Agent 编译图与 `AgentDispatcher` |
| `dispatcher.py` | 会话调度器：先检查是否有挂起 HITL interrupt（直接 `Command(resume=...)`）；否则调 `router.route()`，低置信进 `clarify_graph`，命中后按独立 `thread_id = conversation:{cid}:agent:{agent_id}` 分发 |
| `router.py` | 三层意图路由：L1 正则规则（`app/intent_rules.yaml`）→ L2 Embedding 召回（Milvus `intent_examples`）→ L3 LLM 受限分类（先判 `business` / `no_business`，高置信 `> 0.80` 才路由，否则确定性 clarify） |
| `agents.py` | **6 个子 Agent 注册表**（允许的 `goals`、`allowed_tools`、`allowed_actions`、`tool_args` 参数白名单、独立 prompt 片段与 focus 过滤视图）：`shopping_agent`、`order_agent`、`after_sale_agent`、`coupon_agent`、`account_agent`、`general_agent` |
| `graph.py` | `StateGraph` 拓扑装配：`prepare → (router) → parser → planner → approval_prompt/wait → executor → verify_evidence → (action_approval_prompt/wait → write_executor) → responder → verify_answer → finalize`（含 `clarify` / `fallback` 分支与 `build_clarify_graph`） |
| `node.py` | （约 2024 行，P2 待拆分）上述所有图节点的实现与条件边路由函数、意图/计划校验、证据校验、回复生成与焦点/语义记忆收敛 |
| `state.py` / `intent.py` / `plan.py` / `agent_slots.py` / `failure_code.py` | 图状态 Schema、结构化输出模型（`Intent` / `Plan` / 按 Agent 裁剪的槽位模型）、统一失败码与兜底文案 |
| `ui_action_registry.py` | **UI 操作卡片与分级写动作的唯一注册表**（Tier A `agent_write_direct` 8 项、Tier B `agent_write_confirm` 8 项、Tier C `ui_handoff` 12 项），声明参数白名单、证据类型与回答禁止词 |
| `ui_action_requests.py` | **显式意图前置门禁**（fail-closed）：仅用户本轮明确提出某操作诉求时，才将该 action 暴露给 planner，并在进入 responder/verify_evidence 前二次拦截未请求动作 |
| `ui_action_gates.py` | **只读 evidence 确定性门禁**：校验订单状态、商品/购物车/地址存在性并补全内部执行参数（如 `cartItemId`），不满足时拦截卡片 |
| `ui_action_writes.py` | Tier A/B 写动作执行器（调 `tools._internal_agent_write_request` + `Idempotency-Key`）及 Tier B 确认摘要生成器 |
| `ui_actions.py` | UI 交接门面（`UiActionProposal`、归一化与门禁封装） |
| `ui_action_answer_guard.py` | 回答硬校验：防止 `ui_handoff` 卡片谎称“已取消/已提交/已打开”、防止泄露内部 action 字段名或无卡片却引导点卡片 |
| `after_sale_answer_guard.py` | 售后防幻觉硬校验（8 条确定性规则）：禁止泄露后端字段、禁止虚构已提交/已退款/保证退款、校验预检结论一致性/免责声明/规则号与单号溯源/状态一致性 |

### 3.3 `app/` 基础设施与路由层

| 文件 / 目录 | 职责边界 |
|---|---|
| `main.py` | FastAPI 入口与 lifespan（Redis、graph1 runtime、Milvus 预热、意图索引预热、政策索引健康检查、后台告警循环）；挂载 4 个 router 及 `/health`、`/health/policy-index` |
| `routes/auth.py` | 统一入站 `X-Internal-Token` 鉴权依赖 `verify_internal_token`（fail-closed + 常量时间比对） |
| `routes/stream.py` | `POST /agent/chat/stream`（受 `verify_internal_token` 保护），绝对 deadline 管理、15s 心跳、事件帧编码与整轮校验后 `done` 下发 |
| `routes/chat.py` | `POST /agent/chat`（受 `verify_internal_token` 保护），遗留同步路径，仍引用旧 `app/graph.py` |
| `routes/internal.py` | Java → Python 内部治理接口：`/internal/profile/memory/clear`、`/internal/profile/memory/vector-sync` |
| `routes/observability.py` | `/metrics`（Prometheus）与 `/health/alerts`（滚动窗口告警快照），均受 `verify_internal_token` 保护 |
| `tools.py` | （约 1745 行，P2 待拆分）16 个 `@tool` 只读工具（商品 4 + 订单/优惠券/试算/账户 8 + 售后 4）与 `_internal_agent_write_request` 写桥接封装，统一携带 `X-Internal-Token` / `X-User-Id` / `X-Request-Id` |
| `turn_budget.py` | 整轮预算控制（默认 `TURN_BUDGET_S=45s`）与超时异常识别（含 `APITimeoutError` 异常链穿透） |
| `observability.py` / `metrics.py` / `alerts.py` / `benchmark_timing.py` | 统一打点门面（工具/Java 调用/RAG/意图路由/轮次/fallback 指标）、滚动窗口告警与压测按需计时（`AGENT_BENCH_TIMING=1`） |
| `trace_context.py` / `logging.py` / `context.py` | ASGI `TraceIdMiddleware`（`X-Request-Id` ContextVar 跨协程/线程池透传）、`[traceId:...]` 日志注入、`user_id_var` 上下文 |
| `milvus.py` / `embedding.py` / `search_ladder.py` / `create_product_milvus.py` / `create_policy_milvus.py` | Milvus Lite 单例（4 集合：`products`, `policies`, `user_memories`, `intent_examples`）、`text-embedding-v4`（1024 维）、N2 降级检索阶梯（L0→L3，价格不放宽）与全量建库脚本 |
| `after_sale_rules.py` / `policy_rag.py` / `policy_analysis.py` / `policy_governance.py` / `after_sale_policy_eval.py` | 售后政策 YAML 加载、RAG 检索、规则冲突/遮蔽静态分析、CI 治理门禁与版本发布流水线 |
| `semantic_memory.py` / `get_history.py` / `get_focus.py` / `save_focus.py` / `focus_middleware.py` | 长期语义记忆（MySQL 权威 + Milvus 检索 + 召回回表校验）、会话历史拉取（降级状态机）、Redis 焦点 CAS 读写与商品编造溯源守卫 |
| `prompts/system.py` / `prompts/blocks.py` | 提示词模板（含 `PROMPT_VER=v5` 及 `graph1` 各节点 prompt 片段） |

---

## 4. 前端静态资源结构速查（`src/main/resources/static/`）

前端采用**零构建、原生经典脚本按序加载**，分为商城前台与管理后台两个独立 SPA 壳。

### 4.1 商城前台（`index.html`）

- **运行时与基础层**：`vendor/vue.global.prod.js`、`js/utils.js`、`js/api.js`（唯一 HTTP/SSE 传输层，带 `Bearer`、401 清理与 `streamSupportMessage`）、`js/data.js`（仅展示配置与目录缓存）、`js/store.js`（`Catalog/Cart/Coupons/Addr/Orders/Fav/Auth` 域对象）、`js/router.js`（hash 路由）、`js/app.js`（挂载与 `bootstrap()`）。
- **样式**：`css/base.css` 定义主题变量、公共控件与状态，`css/storefront.css` 负责导航、轮播和商品网格，`css/pages.css` 负责账户、订单、售后与秒杀，`css/purchase.css` 负责登录、商详和交易弹窗，`css/service.css` 负责客服与消息。
- **目录分类**：`HomeView.js` 使用 `GET /api/categories` 返回的分类名称，按原值传给 `GET /api/products?cat=...`。分类由商品表聚合，新增类别随目录加载进入「更多分类」。
- **图标与图片**：`js/components/Icon.js` 注册 `s-icon`，`img/orbit.svg` 是两端共用标志。访客使用 `js/data.js` 配置的本地轮播（`img/studio.webp`、`room.webp`、`run.webp`），登录后优先读取后台配置。`Thumb.js` 优先展示服务端商品图，缺图或加载失败时按品名匹配 `img/catalog/` 中标注的示意图，无匹配时使用分类图标。示意图不参与商品数据、规格或定价。
- **视图组件（`js/components/`）**：
  - 浏览与导购：`HomeView.js`、`ProductCard.js`、`Thumb.js`、`Detail.js`、`SeckillView.js`、`ReviewForm.js`
  - 交易与账户：`CartDrawer.js`、`Checkout.js`、`OrderPanel.js`、`OrderDetail.js`、`AfterSalePanel.js`、`AfterSaleForm.js`、`AddressPanel.js`、`AddrForm.js`、`CouponPanel.js`、`CouponCard.js`、`FavoritesView.js`、`FavPanel.js`、`Me.js`、`LoginView.js`、`BottomNav.js`
  - 客服与帮助：`SupportView.js`（SSE 渲染、UI 交接卡片、`approvalId` 审批确认与卡片退役）、`MessagesView.js`、`HelpCenter.js`

### 4.2 管理后台（`admin/index.html`）

- **入口与传输层**：`admin/api.js`（管理员 `typ=ADMIN` JWT）、`admin/app.js`（权限导航、快捷查找与手机抽屉）、`admin/components/ui.js`、`admin/admin.css`、`admin/seckill.html`。
- **业务与运维页面（`admin/components/`）**：
  - 监控与运维：`dashboard.js`（总览）、`business.js`（经营看板/GMV 趋势）、`alerts.js`（告警历史/确认/静默）、`failures.js`（死信故障恢复与重放审计）、`reconcile.js`（秒杀对账差异与冻结隔离）
  - 业务管理：`activities.js`（秒杀活动）、`aftersales.js`（售后审核）、`orders.js`、`products.js`、`coupons.js`、`banners.js`、`admin-users.js`（四类管理员 RBAC 账号）
