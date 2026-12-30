# 03 · 环境配置、测试验证与排障手册

> 本文提供可直接复制执行的本地配置清单、编译/单测/门禁/压测命令与可观测性排障入口。
> 所有命令均基于当前仓库实际路径验证，示例默认使用 **Windows PowerShell**。

---

## 1. 环境变量清单与本地启动前置

仓库提供两份零真实密钥的模板文件：根目录 [.env.example](../../.env.example) 与 [agent-service/.env.example](../../agent-service/.env.example)。本地开发时复制为 `.env` 或在运行环境注入，**严禁提交任何 `.env` 文件或真实密钥**。

### 1.1 Java 后端环境变量（对照 `.env.example` 与 `application.yaml`）

| 环境变量 | 必填性 | 默认值 / 说明 |
|---|---|---|
| `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` | 必填（启动需 MySQL） | MySQL 8 连接，库名 `saleswithagent`；升级环境前确认已执行 `docs/sql/` 下最新幂等迁移脚本（尤其是 `stability_hardening.sql`） |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | 必填（JWT 黑名单/秒杀/焦点） | 默认 `127.0.0.1:6379` |
| `JWT_SECRET` | **强制必填** | Base64 编码的 >=256-bit HMAC 密钥（如 `openssl rand -base64 32`）；未配置时 Spring 启动失败 |
| `JWT_TTL_SECONDS` | 可选 | JWT 有效期（**单位：秒**），默认 `7200`（2 小时） |
| `INTERNAL_TOKEN` | **联调必填** | Java ↔ Python 双向共享密钥；未配置时 `InternalTokenService` fail-closed 拒绝全部内部请求 |
| `AGENT_BASE_URL` | 可选 | Python Agent 服务地址，默认 `http://127.0.0.1:8000` |
| `PAYMENT_CALLBACK_TOKEN` | 秒杀回调必填 | `POST /api/payments/seckill/callback` 的 `X-Payment-Token`；未配置时 fail-closed 拒绝 |
| `OUTBOX_MODE` / `KAFKA_BOOTSTRAP_SERVERS` | 可选 | 默认 `in-process`（免 Kafka）；切 `kafka` 时需启动 `docs/docker-compose.kafka.yml` |
| `ELASTICSEARCH_ENABLED` / `ELASTICSEARCH_URL` / `ELASTICSEARCH_USERNAME` / `ELASTICSEARCH_PASSWORD` | 可选 | 默认开启但带短超时+冷却期，ES 未起时自动降级 MySQL `LIKE`；本地 ES 见 `docs/docker-compose.elasticsearch.yml` |
| `AFTER_SALE_POLICY_VERSION` | 可选 | 售后政策版本覆盖，默认 `2026-12-21.2`（须与 `after-sale-rules.json` 一致） |
| `AGENT_STREAM_IDLE_TIMEOUT_SECONDS` / `SUPPORT_TASK_LEASE_SECONDS` / `SUPPORT_APPROVAL_TTL_SECONDS` | 可选 | 分别默认 `45`、`90`、`900`（秒） |
| `FEISHU_ALERT_ENABLED` / `FEISHU_WEBHOOK_URL` / `FEISHU_WEBHOOK_SECRET` | 可选 | 不配 `FEISHU_WEBHOOK_URL` 时自动跳过飞书推送 |

### 1.2 Python `agent-service` 环境变量（对照 `agent-service/.env.example` 与源码）

| 环境变量 | 必填性 | 默认值 / 说明 |
|---|---|---|
| `JAVA_BASE_URL` | **启动必填** | Java 后端地址，如 `http://127.0.0.1:8080` |
| `INTERNAL_TOKEN` | **启动必填** | 必须与 Java `INTERNAL_TOKEN` 完全一致；未配时所有受保护入站端点返回 `503` |
| `REDIS_URL` | **启动必填** | 会话焦点存储，如 `redis://127.0.0.1:6379/0` |
| `DASHSCOPE_API_KEY` | **启动必填** | DashScope OpenAI 兼容模型与 `text-embedding-v4` 凭据（仅 Python 持有，Java 无需） |
| `MODEL_NAME` / `DASHSCOPE_BASE_URL` | 可选 | 默认 `qwen-plus` 与 `https://dashscope.aliyuncs.com/compatible-mode/v1` |
| `CHECKPOINT_DB_URL` / `APP_ENV` / `CHECKPOINT_POOL_SIZE` | 生产必填 / 本地可选 | 独立 Postgres Checkpointer DSN（本地未配时降级 `InMemorySaver`；`APP_ENV=production` 强制要求）；池大小默认 `5` |
| `TURN_BUDGET_S` / `LLM_TIMEOUT_S` / `LLM_MAX_RETRIES` / `EMBED_TIMEOUT_S` / `EMBED_MAX_RETRIES` | 可选 | 默认 `45` / `20` / `1` / `10` / `1` |
| `SEMANTIC_MEMORY_ENABLED` / `SEMANTIC_MEMORY_TOP_K` / `SEMANTIC_MEMORY_MIN_SCORE` | 可选 | 默认 `1` / `5` / `0.30` |
| `AFTER_SALE_POLICY_FILE` / `APPROVAL_REQUIRED_TOOLS` / `AGENT_BENCH_TIMING` | 可选 | 灰度政策 YAML 路径；额外要求审批的工具白名单；设 `1` 开启压测计时日志 |
| `OBS_ALERT_*` | 可选 | 进程内滚动窗口告警阈值与采样下限（详见 `agent-service/ops/observability/README.md`） |

### 1.3 空库初始化（可复现建表 + 按版本迁移 + 测试数据）

仓库提供统一的迁移清单 [docs/sql/init/manifest.txt](../../docs/sql/init/manifest.txt)（`001` 基础 14 表 → `002..015` 既有增量迁移；自动跳过历史老库专用的 `user_profile_open_attributes.sql`），并通过 `schema_migration_history` 记录版本号与 SHA-256 校验和。脚本执行时仅在临时副本中剥离旧 SQL 的硬编码 `USE saleswithagent;`，不改动原文件。

```powershell
# 仅演练查看迁移顺序（不连接 MySQL）
powershell -ExecutionPolicy Bypass -File .\scripts\init-db.ps1 -DryRun -WithSeed

# 从空库初始化并导入开发测试数据（顾客 13800138000 / test123456，管理员 admin / admin123456）
$env:DB_PASSWORD = '<your-mysql-password>'
powershell -ExecutionPolicy Bypass -File .\scripts\init-db.ps1 -Database saleswithagent -WithSeed

# 如需同时导入 2000 条大商品目录并补齐搜索投影
powershell -ExecutionPolicy Bypass -File .\scripts\init-db.ps1 -Database saleswithagent -WithSeed -WithBulkProducts

# Linux / macOS / CI 等价命令
# ./scripts/init-db.sh --database saleswithagent --with-seed
```

> ⚠️ **安全说明**：`-Reset` 删除重建数据库必须同时传入 `-Force`；`02_seed_test_data.sql` 中的测试账号仅限本地开发/测试环境使用，严禁用于生产。

### 1.4 一键本地依赖（Docker Compose）

根目录 [docker-compose.yml](../../docker-compose.yml) 按 `profiles` 分层编排基础依赖（全部密码通过 `.env` 注入，不硬编码真实密钥）：

```powershell
# 核心依赖：MySQL 8.0 + db-init（自动运行 scripts/init-db.sh）+ Redis 7 + Postgres 16（Checkpointer）
docker compose --profile core up -d

# 按需追加 Elasticsearch（pinyin）与 Kafka（KRaft）
docker compose --profile core --profile es up -d
docker compose --profile core --profile kafka --profile es up -d

# 本机若 3306 已被现有 MySQL 占用，可在 .env 设置 MYSQL_PORT=13306 并同步修改 DB_URL
# 控制初始化参数：INIT_DB_ARGS="--with-seed --with-bulk-products"（默认 --with-seed）
```

> **Postgres 连接串变量**：`.env` 中还需设置 `POSTGRES_PASSWORD`（供 Checkpointer 容器使用），Python 侧对应 `CHECKPOINT_DB_URL=postgresql://postgres:<password>@127.0.0.1:5432/agent_checkpoint`。

### 1.5 本地启动命令

```powershell
# 终端 1：启动 Java 后端（8080，需先配置上述必填环境变量）
.\mvnw.cmd spring-boot:run

# 终端 2：启动 Python Agent 服务（8000；Windows 使用 --reload 以匹配 Postgres SelectorEventLoop）
Push-Location agent-service
$env:PYTHONUTF8 = '1'
& .\.venv\Scripts\python.exe -m uvicorn app.main:app --host 127.0.0.1 --port 8000 --reload
Pop-Location
```

---

## 2. Java 编译与测试验证

> **测试配置说明**：`src/test/resources/application.properties` 已内置测试专用占位密钥（`app.jwt.secret`、`app.internal.token`、`app.payment.callback-token`），并关闭了会写库的后台定时任务（`app.seckill.alert-scheduler-enabled=false`、`app.support.task.recovery-enabled=false`、`app.memory.vector-sync.enabled=false`）。

```powershell
# 仅编译主代码与测试代码
.\mvnw.cmd -DskipTests test-compile

# 纯离线核心单元测试（无需 MySQL / Redis / ES / Python 进程）
.\mvnw.cmd test "-Dtest=SecurityP0Test,PythonAgentStreamTest,SeckillCircuitBreakerTest,UserMemoryVectorSyncTest,AfterSaleRuleMetadataServiceTest,AuthInterceptorTest,AdminRbacTest,SeckillAdminPolicyTest,FeishuAlertNotifierTest,ProductSearchServiceTest,ElasticsearchProductIndexClientTest,KafkaOutboxPublisherTest"

# 运行全量 Java 测试（注：*IntegrationTest 需要本地 MySQL / Redis 就绪；ES 未启动时 ProductSearchElasticsearchIntegrationTest 会自动 Assumptions skip）
.\mvnw.cmd test
```

---

## 3. Python 离线测试、政策治理、评测与前端脚本

Python 虚拟环境位于 `agent-service/.venv/`，所有单测脚本均直接以 `.venv\Scripts\python.exe` 运行（不依赖 `pytest`）。

### 3.1 推荐离线单测集合（无需外部网络/真实模型/Java 进程）

```powershell
$py = "agent-service\.venv\Scripts\python.exe"
$tests = @(
  "agent-service\scripts\test_internal_auth.py",     # P0 入站 fail-closed / 401 / 503 / /health
  "agent-service\scripts\test_graph1.py",            # graph1 多 Agent 主图编排
  "agent-service\scripts\test_agent_subgraphs.py",   # 6 个独立子图、dispatcher、独立 thread、clarify
  "agent-service\scripts\test_intent_router.py",     # L1/L2/L3 意图路由与工具权限
  "agent-service\scripts\test_ui_action_registry.py",# UI 卡片注册表与分级门禁
  "agent-service\scripts\test_ui_actions.py",        # UI 交接门禁与回答硬校验
  "agent-service\scripts\test_ui_action_writes.py",  # Tier A 直写、Tier B HITL 暂停/恢复/取消
  "agent-service\scripts\test_after_sale_policy.py", # 售后规则引擎、政策 RAG、回答守卫
  "agent-service\scripts\test_policy_governance.py", # 版本同步、冲突分析、发布门禁
  "agent-service\scripts\test_budget_timeout.py",    # 整轮 45s 预算与 resolve_run 超时
  "agent-service\scripts\test_sse.py",               # SSE 协议、心跳、校验后 done 下发
  "agent-service\scripts\test_fabrication_guard.py", # 商品编造溯源守卫
  "agent-service\scripts\test_service_tools.py",     # 订单/优惠券/试算/账户只读工具
  "agent-service\scripts\test_product_detail.py",    # 商品详情工具与异常兜底
  "agent-service\scripts\test_search_ladder.py",     # N2 检索降级阶梯
  "agent-service\scripts\test_n3_reback.py",         # N3 回表校验
  "agent-service\scripts\test_focus.py",             # Redis 焦点推导与 CAS
  "agent-service\scripts\test_profile_memory.py",    # 用户画像记忆提取与渲染
  "agent-service\scripts\test_semantic_memory.py",   # Milvus 语义记忆与向量重试 helper
  "agent-service\scripts\test_observability.py",     # traceId、Prometheus 指标、滚动告警
  "agent-service\scripts\test_failure_code.py",      # 失败码与兜底文案
  "agent-service\scripts\test_prompt_catalog.py",    # 提示词 40 品类对齐
  "agent-service\scripts\test_create_milvus.py",     # 建库脚本分页/暂存切换/回滚逻辑
  "agent-service\scripts\test_perf_benchmark.py"     # 压测脚本统计与判定逻辑
)
foreach ($t in $tests) {
  Write-Host ">>> $t"
  & $py $t
  if ($LASTEXITCODE -ne 0) { throw "FAILED: $t" }
}
```

> **需要真实外部依赖的测试**：`agent-service\scripts\test_graph1_postgres.py` 需要配置真实 `CHECKPOINT_DB_URL`（PostgreSQL）运行。

> **PR 自动检查**：上述离线集合已接入 [.github/workflows/ci.yml](../../.github/workflows/ci.yml)（Java 15 个单测类 / Python 24 个离线脚本 / 前端 SSE + 秒杀 + JS 语法检查）。`test_intent_router.py` 因既有用例漂移暂未纳入阻断检查。

### 3.2 政策治理 CI 门禁与发布脚本

```powershell
Push-Location agent-service
# 等价于 .github/workflows/policy-governance.yml（版本同步 + Java 元数据逐条对齐 + 冲突分析 + 28 例回归）
& .\.venv\Scripts\python.exe scripts\ci_policy_gate.py --java-root ..

# 单独检查版本同步 / 规则冲突 / 发布预演
& .\.venv\Scripts\python.exe scripts\check_policy_version_sync.py --java-root ..
& .\.venv\Scripts\python.exe scripts\analyze_policy_conflicts.py --policy app\policies\after_sale_policy.yaml
& .\.venv\Scripts\python.exe scripts\policy_release.py --dry-run
Pop-Location
```

### 3.3 离线评测、建库与性能压测（⚠️ Milvus 锁提醒）

- **⚠️ 运行 `eval.py`、建库脚本或 `policy_release.py --build-index` 前，必须先停掉占用 `agent-service/data/milvus.db` 的 `uvicorn` 进程**（Milvus Lite 单进程文件锁），并保持 Java 后端运行（供回表/商品拉取）。
- **检索/端到端金标评测**（当前 `scripts/golden.jsonl` 共 20 条，P2 待扩充）：
  ```powershell
  Push-Location agent-service
  & .\.venv\Scripts\python.exe scripts\eval.py          # 仅检索层（需停 uvicorn、启 Java）
  & .\.venv\Scripts\python.exe scripts\eval.py --e2e    # 端到端层（会消耗真实模型调用）
  Pop-Location
  ```
- **重建向量库**（须先停 `uvicorn`）：
  ```powershell
  Push-Location agent-service
  & .\.venv\Scripts\python.exe -m app.create_product_milvus
  & .\.venv\Scripts\python.exe -m app.create_policy_milvus
  Pop-Location
  ```
- **性能与故障隔离压测**：完整流程见 [docs/Agent-performance-benchmark.md](../Agent-performance-benchmark.md)（含 `java agent-service/scripts/JavaHttpProbe.java` 与 `perf_benchmark.py agent|mall|summarize`）。

### 3.4 前端离线检查（Node.js，无需浏览器）

```powershell
# 目录请求乱序、分页、排序、轮播和图片资源检查
node agent-service\scripts\test_frontend_catalog.cjs
# SSE 解析与 SupportView 状态机检查
node agent-service\scripts\test_frontend_sse.cjs
# 秒杀前端逻辑检查
node agent-service\scripts\test_frontend_seckill.cjs
# 可选：对改动过的前端 JS 文件做语法检查
node --check src\main\resources\static\js\components\SupportView.js
node --check src\main\resources\static\admin\components\failures.js
```

---

## 4. 可观测性端点与排障手册

### 4.1 端点鉴权与用途矩阵

| 服务 | 端点 | 鉴权要求 | 用途 |
|---|---|---|---|
| Python (`8000`) | `GET /health` | **无**（公开存活探针） | 仅返回 `{"status": "ok"}`，供容器/负载均衡探测 |
| Python (`8000`) | `GET /metrics` | **`X-Internal-Token`** | Prometheus 文本指标（预检、RAG、工具、Java 调用、意图路由、轮次/fallback） |
| Python (`8000`) | `GET /health/alerts` | **`X-Internal-Token`** | 进程内滚动窗口告警快照（`ok` + `active_alerts`） |
| Python (`8000`) | `GET /health/policy-index` | **`X-Internal-Token`** | 检查 Milvus `policies` 集合是否加载且含当前 `policy_version`，同时刷新指标与告警 |
| Java (`8080`) | `GET /actuator/health` / `info` / `metrics` | 无详情泄露（`show-details: never`） | Micrometer 指标（`outbox.*`、`seckill.circuit.*`、`support.task.recovery`、`profile.semantic.memory.vector_retry`） |
| Java (`8080`) | `GET /api/admin/failures` 等 | 管理员 JWT（`typ=ADMIN` + RBAC） | 死信事件列表、一致性核对、人工幂等重放与审计 |

### 4.2 常见问题速查

1. **内部接口返回 `503 internal authentication not configured`**：Python 侧未设置或设空了 `INTERNAL_TOKEN`（fail-closed）；检查 `agent-service/.env` 并重启服务。
2. **内部接口返回 `401`**：检查 Java `INTERNAL_TOKEN` 与 Python `INTERNAL_TOKEN` 是否完全一致；检查请求是否携带 `X-Internal-Token`。
3. **Python 调 Java `/internal/**` 返回 `400` / `403` / `404`**：`400` 通常是缺失或非数字 `X-User-Id`；`403`/`404` 通常是会话不属于当前 `userId` 或会话不存在（切勿在会话接口传 `X-User-Id: 0`）。
4. **跨服务链路排障**：从前端响应头或任意一侧日志中取 `X-Request-Id`，按 `[traceId:<id>]` 同时检索 Java 网关日志、Python Agent 日志与 Java `/internal` 日志即可还原完整调用链。
5. **客服消息卡在 `AWAITING_REPLY` 或提示“当前会话有消息正在处理”**：检查 `agent_turn_tasks` 表对应会话的 `PENDING/PROCESSING` 任务租约；正常运行下 `AgentTurnRecoveryService` 会在租约（默认 90s）过期后自动接管恢复，若进入过写阶段则会转 `NEEDS_REVIEW` 待人工核对。
6. **秒杀入口提示系统繁忙（`SYSTEM_BUSY`）**：仅 `OUTBOX_MODE=kafka` 下可能触发 `SeckillCircuitBreaker` 熔断；查看管理后台监控概览或 `/actuator/metrics/seckill.circuit.open`，排查 Kafka 消费 lag（阈值 1000）或 Redis Stream pending（阈值 500）。
7. **Milvus 打开报文件锁错误**：确认没有后台残留的 `uvicorn` 或建库/评测 Python 进程同时持有 `agent-service/data/milvus.db`。
