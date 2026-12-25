# 04 · 当前交接态快照与后续演进路线图

> 本文件帮助接手 AI 在 30 秒内看懂当前仓库 `git status` 为何存在大量未提交改动、哪些改动属于同一主题，以及接下来 **P1 / P2** 演进任务的具体落地抓手。
> ⚠️ **工作区铁律**：在未获主人明确授权前，**严禁**对当前未提交改动执行 `git reset`、`git checkout --`、`git restore`、`git clean`，也不要擅自 `git commit` 或 `git push`。

---

## 1. 当前工作区未提交变更分组快照

当前工作区相对于最近一次提交（`988b36c feat：agent模块Chore/merge agent service (#11)`）包含 **五组清晰可区分的未提交演进**（全部已保留在工作区，尚未拆分提交）：

### A 组：已完成并验证的 P0 安全与工程卫生修复（最新一轮）

这组修复消除了默认密钥、fail-open 鉴权、越权会话访问与依赖版本漂移等最高风险项，并配有纯离线自动化单测：

- **密钥与配置卫生**：
  - 新增根目录 [.env.example](../../.env.example)，移除了 `src/main/resources/application.yaml` 中的硬编码默认密码/密钥，`JWT_SECRET`、`INTERNAL_TOKEN`、`PAYMENT_CALLBACK_TOKEN` 全部改为环境变量注入；
  - `src/test/resources/application.properties` 补齐测试专用占位密钥，保证离线单测开箱即跑；
  - `run.log` 从 Git 跟踪中移除，根 `.gitignore` 补齐 `.env.*`（例外 `!.env.example`）与 `run.log`；
  - `pom.xml` 统一 `jjwt-api` / `jjwt-impl` / `jjwt-jackson` 至 `${jjwt.version}` = `0.12.6`；
  - `agent-service/requirements.txt` 锁定全部 14 个核心依赖版本。
- **Java 侧安全加固**：
  - `Security/InternalTokenService.java`：未配置/空头一律 **fail-closed** + `MessageDigest.isEqual` 常量时间比对；
  - `Interceptor/PythonAgentInterceptor.java` + `Agent/AgentController/InternalController.java`：优先校验 `X-Internal-Token`，安全解析 `X-User-Id`（非法返回 `400`，允许 `0` 仅用于系统拉取商品），对 `/internal/conversations/{id}/context` 实施拦截器 + 控制器**双重会话归属校验**（`403`/`404`）；
  - `Controller/SeckillPaymentController.java`：`X-Payment-Token` fail-closed + 常量时间比对；
  - `Security/JwtTokenService.java`：配置语义明确为秒级 `app.jwt.ttl-seconds`（默认 `7200`）；
  - `Agent/PythonAgentReply.java`、`Agent/PythonAgentStream.java`、`Agent/AgentService/SemanticMemoryClient.java`：出站统一携带 `X-Internal-Token`；
  - 新增离线单测：`src/test/java/com/chx/saleswithagent/SecurityP0Test.java`。
- **Python 侧入站鉴权加固**：
  - 新增 `agent-service/app/routes/auth.py`（`verify_internal_token`：未配置 `503` fail-closed，错误/缺失 `401`）；
  - 统一挂载到 `app/routes/chat.py`、`app/routes/stream.py`、`app/routes/internal.py`、`app/routes/observability.py` 以及 `app/main.py` 的 `/health/policy-index`；新增匿名存活探针 `GET /health`；
  - 新增离线单测：`agent-service/scripts/test_internal_auth.py`。

### B 组：系统稳定性加固（对应 `docs/Agent-完成步骤清单.md` 第 43 节）

- **客服任务恢复、同会话并发互斥与 HITL 审批绑定**：`docs/sql/stability_hardening.sql`、`SupportRepository`、`SupportServiceImpl`、`AgentTurnRecoveryService`、`PythonAgentStream`、`SupportController`、`MessageRequest`、`SupportView.js`、`SupportTaskRecoveryIntegrationTest`、`SupportRetryTest`。
- **Outbox 租约安全与死信恢复闭环**：`OutboxEvent`/`OutboxRepository`/`OutboxRelay`、`KafkaDltAuditListener`、`KafkaOutboxConfig`、`FailureEventRepository`、`FailureRecoveryService(+Impl)`、`AdminFailureController`、`FailureEventVO`、管理端 `static/admin/components/failures.js`、`OutboxLeaseIntegrationTest`、`FailureRecoveryIntegrationTest`。
- **秒杀动态熔断**：`SeckillCircuitBreaker`、`Mq/SeckillCircuitMonitor`、`SeckillKafkaLagInspector`、`SeckillAdmissionServiceImpl`、`SeckillCatalogServiceImpl`、`SeckillMonitorServiceImpl`、`SeckillAlertScheduler`、`SeckillCircuitBreakerTest`。
- **语义记忆向量可靠补齐**：`UserMemoryVectorSyncService`、`UserMemoryServiceImpl`、`UserMemoryRepository`、`InternalProfileController`、`SemanticMemoryClient`、`agent-service/app/semantic_memory.py`、`UserMemoryVectorSyncTest`、`UserMemoryVectorSyncIntegrationTest`。
- **Agent 全链路超时与显式 UI 请求门禁**：`agent-service/app/graph1/ui_action_requests.py`、`dispatcher.py`、`agents.py`、`node.py`、`routes/stream.py`、`test_budget_timeout.py`、`test_agent_subgraphs.py`、`test_ui_action_writes.py`。

### C 组：品牌更名“深星空”与客服视觉升级

- `docs/sql/brand_rename_to_shenxingkong.sql`、`PRODUCT.md`、`docs/前端架构文档.md`、`docs/视觉方案对比/**`；
- `static/index.html`、`static/css/{base,pages}.css`、`static/img/{support-avatar.png,support-chat-bg.webp}`、`static/js/api.js`、`HomeView.js`、`SeckillView.js`、`SupportView.js`、`SupportVO.java`、`SupportConversationAvatarIntegrationTest.java`、`agent-service/app/prompts/system.py`、`agent-service/scripts/test_frontend_seckill.cjs`。

### D 组：性能与故障隔离压测体系

- `docs/Agent-performance-benchmark.md`、`agent-service/app/benchmark_timing.py`、`app/llm.py`、`app/observability.py`、`scripts/JavaHttpProbe.java`、`scripts/perf_benchmark.py`、`scripts/test_perf_benchmark.py`。

### E 组：本项目 AI 交接知识库（本轮新增）

- `AGENTS.md`、`CLAUDE.md`、`docs/knowledge-base/{INDEX,01-architecture-and-code-map,02-contracts-and-gotchas,03-dev-test-and-ops,04-handover-status-and-roadmap}.md`。

> **提交建议（待主人拍板后执行）**：未来准备提交时，建议按上述 A/B/C/D/E 主题分 commit 提交，避免把安全加固、业务稳定性改造、品牌改名与压测脚本混在同一个大提交里。

---

## 2. 后续演进路线图与落地指引

### P1 · 工程基础设施与协作体验补齐（推荐优先推进）

| 任务 | 现状缺口 | 落地指引与验收标准 |
|---|---|---|
| **1. 根目录 `README.md`** | 仓库根目录尚无面向人类开发者/GitHub 主页的 `README.md`（只有初始脚手架 `HELP.md`） | 编写精炼的仓库 `README.md`：项目简介、架构图、快速启动（引用 `.env.example`）、核心目录与指向 `AGENTS.md` / `docs/knowledge-base/INDEX.md` 的导航链接。 |
| **2. 全栈本地 `docker-compose.yml`** | 仅有零散的 `docs/docker-compose.kafka.yml` 与 `docs/docker-compose.elasticsearch.yml`，缺少 MySQL + Redis + Postgres（Checkpointer）一键编排 | 在根目录新增 `docker-compose.yml`（可通过 `profiles` 分层：`core` 启 MySQL + Redis + Postgres Checkpointer；`kafka` / `es` 按需启动），所有密码通过 `${VAR:-...}` 读取 `.env`，不硬编码生产密钥；挂载初始化 SQL 说明。 |
| **3. 基础自动化 CI（`.github/workflows/ci.yml`）** | `.github/workflows/` 目前只有售后政策门禁 `policy-governance.yml`，缺少 Java/Python/前端离线单测门禁 | 新增 `.github/workflows/ci.yml`，在 push/PR 时并行跑 3 个纯离线 job：① Java 编译 + 离线单测（`SecurityP0Test` 等不依赖 MySQL 的集合）；② Python 安装 `agent-service/requirements.txt` 并执行 [03-dev-test-and-ops.md](03-dev-test-and-ops.md) §3.1 全部离线脚本；③ Node.js 执行 `test_frontend_sse.cjs` 与 `test_frontend_seckill.cjs`。 |
| **4. 清理代码过时注释** | `WebMvcConfig.java`（asyncTimeout 注释写 `300s`）与 `PythonAgentStream.java`（注释写 `Python 单轮上限 300s`、`任务租约默认 180s`）与实际配置（45s / 90s）冲突 | 仅修正注释与 Javadoc，使其与 `TURN_BUDGET_S=45s`、`app.support.task.lease-seconds=90s` 及 `app.agent.stream.idle-timeout-seconds=45s` 一致；不改变任何运行时超时数值。 |

### P2 · 评测闭环深化与核心大文件重构

| 任务 | 现状与痛点 | 落地指引与验收标准 |
|---|---|---|
| **1. 扩充 `golden.jsonl` 至 50–100 条并跑出实测基线** | `agent-service/scripts/golden.jsonl` 仅 20 条，且部分依赖旧商品库；缺少负例（目录下无此品类应诚实答“暂无”）、多轮追问、售后/订单跨意图样本与修复后的评判口径 | ① 确认新 2000 条 / 40 品类商品库导入 MySQL 并停 uvicorn 重建 Milvus 索引；② 修复 `eval.py` 的 `fail_bucket` 与 `negative_accept` 口径；③ 扩充 `golden.jsonl` 至 50–100 条（覆盖 40 品类、价格硬约束、抽象需求、负例）；④ 固定模型/prompt/阈值参数跑 3 轮，记录 p50/p95 延迟与命中率基线到独立评测报告。 |
| **2. 按职责拆分 `node.py`（2024 行）与 `tools.py`（1745 行）** | 两个文件承载了全部图节点或全部工具封装，单文件过大导致可读性与评审成本高 | **保持对外导入路径兼容**（通过原文件 re-export 或渐进迁移）：<br/>- `app/graph1/node.py` 可拆为：`nodes_intake.py`（`prepare`/`parser`/`clarify`）、`nodes_plan.py`（`planner`/`approval_*`）、`nodes_exec.py`（`execute`/`verify_evidence`/`write_executor`）、`nodes_reply.py`（`responder`/`verify_answer`/`fallback`/`finalize`）；<br/>- `app/tools.py` 可按领域拆为 `tools/` 包（`_http.py` 公共头与错误解析、`products.py`、`orders_account.py`、`after_sale.py`、`writes.py`），并在 `app/tools.py` 保留兼容导出；<br/>- 拆分后须跑通全部 24 个 Python 离线脚本与 `ci_policy_gate.py`。 |
| **3. 归档或下线遗留 `app/graph.py` 与旧同步路径** | `app/graph.py`（9 行旧单 Agent）与 `app/routes/chat.py` 仍并存于代码库，易让新接手者误以为是现役入口 | 评估 `POST /api/support/conversations/{id}/messages` 同步接口是否可切换为复用 `app/graph1/`（收集终态结果同步返回）或正式废弃；完成切换后再删除/归档 `app/graph.py` 与 `app/focus_middleware.py` 等旧单图专属代码，并同步更新 `AGENTS.md` 与 `01-architecture-and-code-map.md`。 |
