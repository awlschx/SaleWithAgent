# 深星空 · SalesWithAgent

深星空是一个带智能客服的全栈商城。用户可以浏览商品、下单、查看订单，也可以在客服会话里问“荣耀 300 限量版多少钱”或“我这笔订单还可以申请售后吗”。Spring Boot 管理商品、订单和交易状态，Python Agent 通过工具查询同一套业务接口，Vue 3 前端在会话中展示查询进度、答复和需要用户确认的操作。

[本地运行](#本地运行) · [本地性能与故障隔离实测](#本地性能与故障隔离实测) · [进一步阅读](#进一步阅读)

## 一次客服请求如何完成

以“我这笔订单还可以申请售后吗”为例。Java 校验登录身份和会话归属，把问题交给 Python。LangGraph 将请求路由到售后 Agent，由它通过 Java 内部接口查询订单和售后资格。售后政策检索提供条款解释，具体订单的资格由 Java 预检判定。Python 校验答复后，Java 将消息写入会话，并通过 SSE 把结果返回前端。

| 模块 | 技术与职责 | 源码入口 |
| --- | --- | --- |
| 商城前台与管理后台 | Vue 3、HTML、CSS，由 Java 同源提供静态页面 | [前端资源](src/main/resources/static/) |
| 商城业务与客服网关 | Java 21、Spring Boot 4、MySQL、Redis，负责鉴权、商品、购物车、订单、秒杀、售后及会话落库 | [Java 后端](src/main/java/com/chx/saleswithagent/) |
| 智能客服 | FastAPI、LangGraph、LangChain，接入 DashScope 模型；Milvus Lite 用于向量检索，PostgreSQL 可持久化工作流检查点 | [Agent 工作流](agent-service/app/graph1/) |

客服按购物、订单、售后、优惠券、账户和通用咨询分为六个子 Agent，各自限定可用工具。Python 通过受鉴权的 Java 内部接口访问业务数据，交易写入和幂等处理集中在 Java。需要二次确认的操作会暂停等待用户决定；下单、支付等操作提供页面入口，由用户在商城完成。[子 Agent 与工具范围](agent-service/app/graph1/agents.py) · [接口契约](docs/knowledge-base/02-contracts-and-gotchas.md)

## 跨 Agent 动态 DAG 调度

客服流式入口使用分层调度：完整匹配的单领域列表查询直接进入专业子图；完整匹配的跨领域独立查询走确定性并行 DAG；其他请求由 Supervisor 一次结构化输出决定单领域子图、跨领域只读计划或澄清。Embedding 召回作为提示，不再用 topK 排除可能被漏召回的其他领域。单领域写操作仍使用原专业子图、权限门禁与确认流程，挂起的 HITL 优先恢复。

例如“购物车里的商品用我已有的券怎么结算最划算”：

```mermaid
flowchart TD
    S[Supervisor 结构化计划] --> V[计划校验]
    V --> A["账户 Agent：购物车"]
    V --> B["优惠券 Agent：可用的已有券"]
    A --> C["订单 Agent：无券基线和逐券试算"]
    B --> C
    C --> D[比较 Java 试算结果]
    D --> E[统一答复校验及收尾]
```

- DAG 由任务 ID、所属 Agent、工具、参数、依赖和类型化证据绑定构成。工具及参数必须同时符合 DAG 注册表、领域权限、只读白名单和 Pydantic schema；审批要求中的工具禁止进入 DAG。
- LangGraph 父图只编译一次，每轮计划写入状态。执行器维护就绪队列，某任务的前驱成功后即并行调度，无需等待整个层级完成。每个 DAG 最多 8 个任务、同轮最多 4 个并发工具调用；一次逐券试算最多 8 张用户券，加一次无券基线。
- 后续参数通过已校验的购物车商品 ID/数量/规格、用户券 ID（非模板 ID）、最近订单号等证据绑定取得。价格使用 Java 返回的应付金额；候选未完整试算时明确提示不能确认全局最优。跨 Agent 只读任务执行领域工具，不各自启动完整子图或写入 checkpoint；最终仍只产生一次 SSE 完成事件及一次会话收尾。
- 目前支持购物车/收藏、优惠券、订单列表/详情/试算、售后列表/资格预检、商品搜索十种只读 DAG 工具；不包含跨域写事务、自动重规划或持久化 DAG 运行状态。依赖失败会阻塞后续节点，保留独立分支的成功结果；全部失败进入 fallback。单域业务仍保留原有工具集合。
- 可观测性：日志包含 `dag start`、`dag task finished` 和 `dag task blocked`，SSE 工具事件携带 Agent 和任务 ID，Prometheus 包含 `agent_dag_tasks_total`、`agent_dag_task_duration_seconds`。部分成功和依赖阻塞可单独统计。

在 `agent-service` 下执行 `.\.venv\Scripts\python.exe scripts/test_dynamic_dag.py` 可离线验证结构化计划、权限/依赖、并行、依赖失败与试算边界（模拟模型、Java 工具和会话写入）。真实模型的计划质量及线上延迟仍需使用测试账号进行端到端验证。

## 本地运行

以下 PowerShell 命令从含有 `pom.xml` 的仓库根目录执行。准备 JDK 21、Python 3.12、MySQL 8 和 Redis。使用已有的商城开发库或测试库，并按当前库版本应用所需迁移。`docs/sql/` 包含增量脚本和示例商品数据，新建空库时需先准备商城基础表。需要跨进程重启恢复 Agent 工作流时，另准备 PostgreSQL 并设置 `CHECKPOINT_DB_URL`。[数据库脚本](docs/sql/) · [环境配置与排障](docs/knowledge-base/03-dev-test-and-ops.md)

1. **配置两个服务。** 参考[Java 配置模板](.env.example)，在启动 Java 的终端或 IDE 运行配置中注入 `DB_URL`、`DB_USERNAME`、`DB_PASSWORD`、`JWT_SECRET`、`INTERNAL_TOKEN` 和相应 Redis 配置。`JWT_SECRET` 使用至少 32 个随机字节的 Base64 编码。首次配置 Python 时，将 [Agent 配置模板](agent-service/.env.example) 复制为同目录的 `.env`，填写 `DASHSCOPE_API_KEY`、`JAVA_BASE_URL`、`REDIS_URL` 和与 Java 相同的 `INTERNAL_TOKEN`。密钥只保存在本地。

2. **在第一个终端启动商城。**

   ```powershell
   .\mvnw.cmd spring-boot:run
   ```

3. **在第二个终端启动 Agent。** 进入服务目录后，新环境先创建虚拟环境并安装依赖。已有项目虚拟环境可直接执行最后一行。

   ```powershell
   cd agent-service
   py -3.12 -m venv .venv
   .\.venv\Scripts\python.exe -m pip install -r requirements.txt
   .\.venv\Scripts\python.exe -m uvicorn app.main:app --host 127.0.0.1 --port 8000 --reload
   ```

4. **验证一笔只读查询。** 打开 [商城首页](http://127.0.0.1:8080/) 确认有商品，再查看 [Agent 健康检查](http://127.0.0.1:8000/health)。用测试账号进入客服，复制商城中一个完整商品名询问价格，对照商品页核实回复。管理端入口为 [管理后台](http://127.0.0.1:8080/admin/index.html)。

## 本地性能与故障隔离实测

下表来自同一商品“荣耀 300 限量版”的查询测试。每个并发请求使用独立会话。业务成功要求出现预期的 `search_products` 工具事件、回复非空、消息已持久化，且 SSE 以 `SENT` 完成。工具耗时只统计成功调用；模型占比按成功请求分别计算后取平均，包含 SDK 和网络等待，排除回复结束后的后台摘要。

| 指标 | 并发 1 | 并发 2 |
| --- | ---: | ---: |
| Agent 业务成功数 / 请求数 | 4/5（80.0%） | 5/6（83.3%） |
| 成功请求端到端耗时 P50 | 12.54 秒 | 13.37 秒 |
| 商品搜索工具 P50 / P95 / P99 | 718 / 821 / 821 毫秒 | 684 / 828 / 828 毫秒 |
| 前台模型调用平均耗时占比 | 89.9% | 91.0% |

两档各有一次请求在调用工具前触发规划参数校验。每档只有 4 或 5 次成功调用，表中 P95 和 P99 均落在各组最大值。一条耗时 13.37 秒的成功请求中，解析、规划和生成答复三次串行模型调用共耗时 12.09 秒，商品搜索耗时 0.68 秒。用户先看到进度，正文在答复校验完成后送达。明确商品查价可以优先验证减少模型调用的收益。

- **Java 到 Python 的 HTTP 基线。** 本机 JDK 客户端预热 20 次后发送 300 次请求，P50 / P95 / P99 为 **1.449 / 2.118 / 2.658 毫秒**。请求在 FastAPI 参数校验阶段按预期返回 422。真实业务从 Java 发出请求到收到 Python 响应头的耗时，本批次缺少对应 Java 日志。
- **Python 停服时的商城查询。** 分类列表和商品列表各请求 100 次。Python 在线时两接口合计 **200/200** 成功，测试环境停掉 Python 后同样 **200/200** 成功，判定同时检查 HTTP 状态和业务返回码。覆盖范围为这两个读接口。

复现时请使用测试账号和测试数据库。真实 Agent 请求会写入测试会话并可能更新记忆，故障隔离测试只在本地测试环境停服。[压测步骤与统计口径](docs/Agent-performance-benchmark.md)

## 进一步阅读

- [代码地图](docs/knowledge-base/01-architecture-and-code-map.md)列出了前端组件、Java 业务模块和 Agent 节点的入口。
- [开发、测试与运维](docs/knowledge-base/03-dev-test-and-ops.md)包含离线回归、向量索引构建、政策校验和服务排障命令。
- [可观测性配置](agent-service/ops/observability/README.md)说明如何查看工具调用、失败回退和服务指标。
