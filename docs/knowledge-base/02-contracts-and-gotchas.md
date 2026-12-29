# 02 · 跨服务契约、安全不变量与已知坑点

> 修改内部接口、鉴权、超时配置、Agent 写动作或售后政策前，请先核对本文的每一条不变量。

---

## 1. Java ↔ Python 内部通信协议与鉴权不变量

### 1.1 双向共享密钥 `X-Internal-Token`（严格 fail-closed）

两侧通过同一共享环境变量 `INTERNAL_TOKEN`（Java 映射为 `app.internal.token`）互相鉴权，**严禁回退为放行或硬编码默认值**：

| 方向 | 校验实现 | 未配置/为空时行为 | 缺头/错误 Token 行为 |
|---|---|---|---|
| Python → Java (`/internal/**`) | `PythonAgentInterceptor` → `InternalTokenService.identify()`（`MessageDigest.isEqual` 常量时间比对） | 拒绝（返回 `401` JSON，启动日志打 warn） | `401` JSON，**不查库、不写 `UserContext`** |
| Java → Python (`/agent/*`, `/internal/*`, `/metrics`, `/health/alerts`, `/health/policy-index`) | `agent-service/app/routes/auth.py::verify_internal_token`（`hmac.compare_digest` 常量时间比对，按请求动态读环境变量） | **`503`** `"internal authentication not configured"` | **`401`** `"invalid internal token"` |

- **匿名例外**：Python 侧**仅** `GET /health` 无需鉴权，只返回 `{"status": "ok"}` 无任何敏感信息。
- **独立支付回调密钥**：Java `POST /api/payments/seckill/callback`（排除在用户 JWT 之外）由 `SeckillPaymentController` 校验 `X-Payment-Token`（配置 `app.payment.callback-token` / `PAYMENT_CALLBACK_TOKEN`），同样采用 `MessageDigest.isEqual` + **fail-closed**。

### 1.2 `X-User-Id` 解析规则与 `0` 号系统同步特例

Python 调 Java `/internal/**` 时必须携带 `X-User-Id` 请求头（`PythonAgentInterceptor.preHandle` 执行）：
- 缺失、空串、非数字或负数：直接返回 **`400`** JSON（不会抛 `NumberFormatException` 导致 `500`）。
- **`X-User-Id: 0` 系统特例**：仅允许用于系统级离线全量商品拉取 `GET /internal/products/all`（见 `agent-service/app/create_product_milvus.py`），绝不允许用于任何用户私有接口或会话接口。
- **会话归属双重纵深校验**：对 `/internal/conversations/{id}/context`：
  1. 拦截器层 `PythonAgentInterceptor` 查 `agent_conversations.user_id`，不存在返回 `404`，`userId <= 0` 或非本人返回 `403`；
  2. 控制器层 `InternalController.agentGetContext` 再次通过 `supportRepository.findConversationOwner(id)` 纵深校验，防止绕过或测试直接调用越权。
- **ThreadLocal 卫生**：`PythonAgentInterceptor` 仅在所有鉴权与归属校验通过后才调用 `UserContext.setUserId(userId)`，并在 `afterCompletion` 中无条件 `UserContext.clear()`。

### 1.3 跨服务 `X-Request-Id` 与写幂等 `Idempotency-Key`

- **全链路追踪**：Header 固定为 `X-Request-Id`（Java `TraceContext.HEADER` / Python `trace_context.REQUEST_ID_HEADER`）。Java `TraceIdFilter` 生成或校验后透传给 `PythonAgentStream` / `PythonAgentReply`；Python `TraceIdMiddleware` 写入 ContextVar 并在所有回调 Java `/internal/**` 的请求中继续携带，串起网关 → Agent → 内部接口日志。
- **Agent 写幂等**：Python 调用 `POST /internal/agent/writes/{action}` 时必须携带 `Idempotency-Key`（取自本次动作的 `action_id`）。Java `InternalWriteService.execute()` 在同一事务内写入 `agent_write_requests`（含 `request_hash = sha256(action + canonicalJson(params))`）：
  - 相同键 + 相同参数且已 `SUCCEEDED`：直接重放缓存结果；
  - 相同键但动作或参数哈希不同：直接拒绝；
  - 业务执行异常：整事务回滚，允许安全重试。

### 1.4 内部端点清单速查

| 方向 | 端点 | 用途与关键约束 |
|---|---|---|
| **Java → Python** | `POST /agent/chat/stream` | 主对话 SSE 入口（`app/graph1/`），需 `X-Internal-Token`、`X-Request-Id` |
| **Java → Python** | `POST /agent/chat` | 遗留同步对话入口（旧 `app/graph.py`），需 `X-Internal-Token`、`X-Request-Id` |
| **Java → Python** | `POST /internal/profile/memory/clear` | 清除用户在 Milvus `user_memories` 的向量，需 `X-Internal-Token` + `X-User-Id` (>0) |
| **Java → Python** | `POST /internal/profile/memory/vector-sync` | 定时重试补齐单条语义记忆向量，需 `X-Internal-Token` + `X-User-Id`（须与 body `userId` 一致） |
| **Java → Python** | `GET /metrics`、`/health/alerts`、`/health/policy-index` | 可观测性与告警端点，均需 `X-Internal-Token` |
| **Python → Java** | `POST /internal/products/search`、`GET /internal/products/rebackSearch`、`GET /internal/products/{id}`、`GET /internal/products/{id}/review`、`GET /internal/products/{id}/reviews`、`GET /internal/products/all` | 商品检索/回表/详情/评价汇总与分页/全量建库（`all` 可用 `X-User-Id: 0`） |
| **Python → Java** | `GET /internal/conversations/{id}/context?beforeMessageId=` | 会话最近历史（双重归属校验 `403`/`404`） |
| **Python → Java** | `GET /internal/orders`、`GET /internal/orders/{orderNo}`、`POST /internal/orders/preview`、`GET /internal/coupons/mine`、`GET /internal/coupons/available`、`GET /internal/cart`、`GET /internal/favorites`、`GET /internal/addresses` | 订单/试算/优惠券/购物车/收藏/地址只读查询（订单详情与地址手机号均脱敏，不含明文手机号） |
| **Python → Java** | `GET /internal/aftersales/policy-metadata`、`GET /internal/aftersales`、`GET /internal/aftersales/{ticketNo}`、`POST /internal/aftersales/precheck` | 售后规则元数据、售后单列表/详情、订单级只读预检（不写库、不锁单） |
| **Python → Java** | `POST /internal/agent/writes/{action}` | 16 项 Tier A + Tier B 写动作统一桥接（必须带 `Idempotency-Key`，用户身份仅取 `UserContext`） |
| **Python → Java** | `GET /internal/profile`、`POST /internal/profile/preferences`、`POST /internal/profile/clear`、`POST /internal/profile/memories`、`POST /internal/profile/memories/{id}/vector-synced`、`POST /internal/profile/memories/resolve` | 用户显式画像读写、语义记忆元数据落库（MySQL 权威）、向量同步回调、召回回表过滤 |

---

## 2. 分级写能力、HITL 状态机与售后防幻觉门禁

### 2.1 三级写能力分级（单一事实源：`app/graph1/ui_action_registry.py`）

| 级别 | `execution` | 覆盖动作（与代码严格对齐） | 执行机制 |
|---|---|---|---|
| **Tier A（低风险直写，8 项）** | `agent_write_direct` | `coupon_claim`, `favorite_add`, `favorite_remove`, `cart_add`, `cart_update_quantity`, `cart_set_selected`, `cart_select_all`, `review_useful` | 经显式意图门禁 + 只读 evidence 门禁后，由 `write_executor` 携 `Idempotency-Key` 调 Java 执行 |
| **Tier B（中风险 HITL，8 项）** | `agent_write_confirm` | `order_cancel`, `order_reorder`, `after_sale_cancel`, `after_sale_return`, `address_delete`, `address_set_default`, `cart_remove`, `cart_delete_selected` | 先暂停发审批卡片并持久化，用户点击确认（带 `approvalId`）后再恢复执行写接口 |
| **Tier C（高风险/复杂表单，12 项）** | `ui_handoff` | `cart_checkout`, `buy_now`, `order_pay`, `order_receive`, `order_review`, `after_sale_apply`, `address_create`, `address_edit`, `favorite_shop_remove`, `seckill_join`, `help_report`, `help_feedback` | Java 写桥接**不实现**这些动作；Agent 仅下发跳转操作卡片，由用户在原业务界面确认提交 |

### 2.2 HITL 写确认状态机（端到端闭环）

1. **隔离线程**：每个子 Agent 拥有独立 LangGraph checkpoint 线程 `conversation:{cid}:agent:{agent_id}`（生产使用独立 PostgreSQL `AsyncPostgresSaver`，配置 `CHECKPOINT_DB_URL`）。
2. **挂起审批**：`verify_evidence` 通过后，Tier B 动作进入 `action_approval_prompt` → `action_approval_wait`（LangGraph `interrupt`），生成确认摘要与 `approval` 元数据（`kind=action_write`, `status=pending`, `id`, `action_id`）。Java `PythonAgentStream` 将其落入该条助手消息的 `extra.approval`。
3. **强制卡片绑定与防重放**：用户点击卡片确认/取消时，前端 `SupportView.js` 必须透传 `approvalId`。Java `SupportRepository.beginTurn` 校验 `approvalId` 对应的 pending 卡片存在、未过期（`app.support.approval-ttl-seconds=900s`）且未消费，并在事务内变更状态；**无 `approvalId` 的纯文本“确认”、过期卡片、重复确认均被后端拒绝**。
4. **恢复执行**：下一轮进入 Python `AgentDispatcher.resolve_run` 时，**优先扫描挂起 interrupt 的 Agent 线程**，直接用 `Command(resume=user_message)` 恢复而不重新走意图路由；确认则进入 `write_executor`（发 `tool` 事件 `write:<action>` 含 `action_id`），取消则走终态；完成后 `done` 帧携带 `approval_resolution`，Java 与前端幂等移除原消息的审批卡片（保留正文）。
5. **崩溃恢复安全策略**：若 `PythonAgentStream` 已观测到 `write:<action>` 事件并标记 `agent_turn_tasks.write_started=1`，进程崩溃后 `AgentTurnRecoveryService` **绝不重跑 Agent**，而是查询 `agent_write_requests` 的真实记录并标记 `NEEDS_REVIEW`，避免重复取消/退货。

### 2.3 售后防幻觉硬门禁（`app/graph1/after_sale_answer_guard.py`）

在 `verify_answer` 阶段以纯确定性正则与证据比对执行（不调用 LLM），任一违规均拦截回复走安全兜底：
1. 禁止泄露后端字段名/代码名（如 `order_no`、`missing_fields`、`afterSaleStatus` 等）；
2. 禁止虚构未发生动作或过度承诺（“已为您提交/转人工/退款到账/保证退款”等；仅当 `write_result.ok == True` 时按实际动作放行对应已执行陈述）；
3. 预检结论必须与 Java `/internal/aftersales/precheck` 一致（`ineligible`/`need_info` 不得说可申请或预检通过，`eligible` 不得说不符合条件）；
4. 预检回答必须包含“最终以实际提交/系统审核为准”类免责声明；
5. `need_info` 必须向用户索要缺失的中文信息项；
6. 回答中引用的规则编号（`AS-xxx`/`SK-xxx`）与售后单号（`AS+数字`）必须来自本轮 `evidence`；
7. 售后单进度陈述不得与证据状态冲突（如 `PENDING_REVIEW`/`APPROVED`/`RETURNING` 不得声称已退款完成）。

---

## 3. 售后政策版本三方对齐机制

当前生效基线版本：**`2026-12-21.2`**。以下四处必须保持严格一致：

1. **Java 规则元数据（订单级资格唯一事实源）**：`src/main/resources/after-sale/after-sale-rules.json`（`policy_version` 与 `rules`；`AfterSaleRuleMetadataService` 启动时校验其与 `app.after-sale.policy-version` 一致，不一致则拒绝启动）。
2. **Java 配置文件**：`src/main/resources/application.yaml` → `app.after-sale.policy-version: ${AFTER_SALE_POLICY_VERSION:2026-12-21.2}`。
3. **Java 服务默认值**：`src/main/java/com/chx/saleswithagent/Service/Impl/AfterSaleServiceImpl.java` → `@Value("${app.after-sale.policy-version:2026-12-21.2}")`。
4. **Python 政策文件**：`agent-service/app/policies/after_sale_policy.yaml`（用于条款解释、RAG 建库、政策回归测试与旧版兼容回退）。

GitHub Actions 门禁 `.github/workflows/policy-governance.yml` 会在 push/PR 及每日定时触发 `agent-service/scripts/ci_policy_gate.py --java-root ..`，依次校验：① 三方版本同步 → ② Python YAML 与 Java `after-sale-rules.json` 规则逐条对齐 → ③ 规则遮蔽/不可达/同优先级冲突分析 → ④ 28 例政策回归 CLI。正式发版还须走 `scripts/policy_release.py` 强制绑定 Milvus 政策索引回执（详见 [agent-service/ops/policy/README.md](../../agent-service/ops/policy/README.md)）。

---

## 4. 已知设计取舍与高频踩坑清单

| 坑点 / 取舍 | 事实真相与应对方式 |
|---|---|
| **订单发货权限** | `POST /api/admin/orders/{orderNo}/ship` 需要管理员 JWT 和 `ORDER_MANAGE` 权限。已登录顾客请求原商城发货路径会收到 `404`，顾客 JWT 请求后台发货会收到 `401`，缺少发货权限的管理员会收到 `403`。后台发货由订单状态机校验待发货状态与售后占用。 |
| **SSE 为何不是逐 token 输出正文？** | **有意设计**（见 `app/routes/stream.py` 顶部注释）。若在 `verify_answer` 之前逐字推送，一旦涉及金额、售后资格或写回执幻觉，用户已经看到错误内容无法撤回。因此正文在图完成校验后通过 `done` 一次性发送，期间靠 `tool`、`progress` 和 15s 心跳保持交互响应。 |
| **超时预算层级与过时注释冲突** | 真实生效层级：`TURN_BUDGET_S = 45s`（Python 整轮绝对 deadline，覆盖路由+checkpoint+LLM+工具+校验）< Java 同步 `PythonAgentReply` 读超时 `60s` < Java 客服任务租约 `app.support.task.lease-seconds = 90s`（流式每 `20s` 续租）；Java SSE 空闲看门狗 `app.agent.stream.idle-timeout-seconds = 45s`（Python 心跳 `15s`）；单次 LLM 默认 `20s`/retry 1，Embedding 默认 `10s`/retry 1。<br/>⚠️ **请忽略** `WebMvcConfig.java`（asyncTimeout 330s 注释写着“Python 单轮上限 300s”）与 `PythonAgentStream.java`（注释写着“Python 300s / 任务租约默认 180s”）中的历史残留注释（已列入 P1 清理项）。 |
| **`app.jwt.ttl-seconds` 单位** | 配置项已更名为 `app.jwt.ttl-seconds`（环境变量 `JWT_TTL_SECONDS`，默认 **`7200` 秒 = 2 小时**），`JwtTokenService` 内部按 `ttlSeconds * 1000L` 计算过期毫秒；不要再误传毫秒值（如 `7200000`）。 |
| **JDK HttpClient HTTP/2 h2c 坑** | `PythonAgentStream` 必须钉死 `HttpClient.Version.HTTP_1_1`。若使用默认 HTTP/2，JDK 对 `http://` 会发送 `Upgrade: h2c`，而 `uvicorn` 不支持 h2c 会导致读不到请求体、FastAPI 报 `422 body: Field required`。 |
| **Milvus Lite 单进程文件锁** | `agent-service/data/milvus.db` 同一时间只允许一个进程打开。跑 `scripts/eval.py`、`create_product_milvus`、`create_policy_milvus` 或 `policy_release.py --build-index` 前**必须先停掉 `uvicorn`**。 |
| **Windows + Postgres Checkpointer 事件循环** | 配置 `CHECKPOINT_DB_URL` 后，`AsyncPostgresSaver` 依赖 `psycopg` async，在 Windows 默认 `ProactorEventLoop` 下会直接报错（`runtime.py` 已有显式校验提示）。Windows 本地需使用 `uvicorn app.main:app --reload` 或 `python app/main.py` 等使用 `SelectorEventLoop` 的方式启动。 |
| **改前端静态资源热加载** | 本地运行 `spring-boot:run` 时，修改 `src/main/resources/static/` 后若未触发自动同步，需确保资源刷新到 `target/classes/static/` 或重启 Java 应用。 |
| **Outbox `in-process` vs `kafka` 模式差异** | `application.yaml` 默认 `OUTBOX_MODE=in-process`（无 Kafka 也能本地开发，不支持 Kafka DLT 审计与秒杀动态熔断探测）；仅当 `OUTBOX_MODE=kafka` 时才启用 `SeckillCircuitMonitor`、Kafka 消费监听与 DLT 审计。 |
