# 项目知识库总索引（Knowledge Base Index）

> 本目录是 **深星空（SalesWithAgent）** 面向 AI 协作者与新接手开发者的**权威事实知识库**。
> 当仓库内的历史文档与本知识库或现役代码存在差异时，**一律以现役代码与本知识库为准**。
> 快速总览与高频命令入口见根目录 [AGENTS.md](../../AGENTS.md)（Claude Code 极简指针见 [CLAUDE.md](../../CLAUDE.md)）。

---

## 1. 知识库专题导航

| 编号 | 文档 | 核心内容 | 典型查阅时机 |
|---|---|---|---|
| 01 | [01-architecture-and-code-map.md](01-architecture-and-code-map.md) | 浏览器 → Java → Python → 工具回调 → 校验下发的完整数据流；Java 包与关键类职责；Python `agent-service` 模块地图（区分现役 `app/graph1/` 与遗留 `app/graph.py`）；前端静态组件清单 | 找代码落点、梳理跨栈调用、判断某个功能归 Java 还是 Python |
| 02 | [02-contracts-and-gotchas.md](02-contracts-and-gotchas.md) | Java ↔ Python 双向端点与 Header 契约、`X-Internal-Token` fail-closed、`X-User-Id`（含 `0` 号特例）与会话归属双重校验、HITL 状态机与售后防幻觉门禁、政策同步与已知坑点 | 改动内部 API / 鉴权 / 超时 / 写动作 / 售后规则 / SSE 协议前必读 |
| 03 | [03-dev-test-and-ops.md](03-dev-test-and-ops.md) | 环境变量全表、本地依赖前置、Java / Python / 前端 / 政策治理 / 性能压测命令与 `eval.py` 注意事项、可观测性端点鉴权矩阵 | 本地启动、跑单测/回归、排查线上或压测问题 |
| 04 | [04-handover-status-and-roadmap.md](04-handover-status-and-roadmap.md) | 当前工作区未提交变更分组快照（已完成 P0 安全与工程卫生修复 vs 业务稳定性加固/品牌更名/压测演进）及 P1/P2 路线图落地指引 | 接手时看懂 `git status`、规划下一阶段 P1/P2 任务 |

---

## 2. 仓库既有文档资产地图（含权威性与漂移标注）

仓库历史上沉淀了多份设计稿、操作 Runbook 与迭代日志。为避免重复造轮子，以下按主题归类，并显式标注**权威状态**与**已知漂移点**：

### 2.1 产品定义与品牌边界

| 文档路径 | 状态 | 适用范围与已知漂移点 |
|---|---|---|
| [PRODUCT.md](../../PRODUCT.md) | 🟡 部分过时（品牌定位权威） | 确立了“深星空”品牌名、响应端覆盖与信息清晰原则；**已知漂移**：文中仍提及“退回内置演示数据”及一个仓库中不存在的 `docs/API-接口清单与后端开发指南.md` 路径，实际前端已全面服务端驱动（`data.js` 无商品/评价假数据），且页脚已改为真实服务端数据源说明。 |

### 2.2 运维 Runbook、CI 与压测指南

| 文档路径 | 状态 | 适用范围与已知漂移点 |
|---|---|---|
| [agent-service/ops/policy/README.md](../../agent-service/ops/policy/README.md) | 🟢 权威 | 售后政策版本同步、规则冲突分析、CI 门禁与 RAG 绑定发布（`policy_release.py`）的标准 Runbook，与 `.github/workflows/policy-governance.yml` 一致。 |
| [.github/workflows/policy-governance.yml](../../.github/workflows/policy-governance.yml) | 🟢 权威 | 仓库目前唯一的 GitHub Actions 门禁定义，监听 Java/Python 售后政策文件与脚本改动并执行 `ci_policy_gate.py`。 |
| [docs/Agent-performance-benchmark.md](../Agent-performance-benchmark.md) | 🟢 权威 | 五项性能与故障隔离压测口径与命令指南（`JavaHttpProbe.java` + `perf_benchmark.py` + `AGENT_BENCH_TIMING=1`）。 |
| [agent-service/ops/observability/README.md](../../agent-service/ops/observability/README.md) | 🟡 部分过时 | Prometheus 指标名、`X-Request-Id` 透传、进程内告警与 `agent_alerts.yml` 描述准确；**已知漂移**：未更新 P0 安全加固后的鉴权要求——现役 `/metrics`、`/health/alerts`、`/health/policy-index` **均要求 `X-Internal-Token`**（Prometheus 抓取需配置自定义 Header），仅 `/health` 匿名可访问。 |
| [agent-service/ops/observability/prometheus/agent_alerts.yml](../../agent-service/ops/observability/prometheus/agent_alerts.yml) | 🟢 权威 | Prometheus 告警规则定义（政策索引不可用、RAG 空命中、工具错误率、fallback 率、planner 非法、Java 内部接口错误）。 |

### 2.3 历史演进清单（变更审计参考）

| 文档路径 | 状态 | 适用范围与已知漂移点 |
|---|---|---|
| [docs/Agent-完成步骤清单.md](../Agent-完成步骤清单.md) | 🟡 历史增量日志（第 43 节较新） | 2900+ 行按时间线记录交易一致性、Outbox/Kafka、秒杀、RBAC、ES 搜索、售后、单仓迁移与第 43 节“系统稳定性加固”；**已知漂移**：早期章节（如交易/秒杀早期步骤）已被后续章节覆写，且尚未写入最近完成的 P0 安全/密钥 fail-closed 与 JWT TTL 单位修复（见 [04-handover-status-and-roadmap.md](04-handover-status-and-roadmap.md)）。适合按节号查某功能的历史设计动机。 |
| [agent-service/.docs/Agent-完成步骤清单.md](../../agent-service/.docs/Agent-完成步骤清单.md) | 🟡 部分过时 | 记录 `agent-service` 从 M1 到单仓迁移前的演进细节；**已知漂移**：顶部的“P0 未闭环（B3 会话归属未做）”“单 Agent / 旧流式”摘要已过时——B3 会话归属双重校验、P0 入站 fail-closed、`app/graph1/` 第二阶段 6 个独立子 Agent、Tier A/B 写桥接均已落地。 |
| [docs/Java-Python-Agent-接入指引.md](../Java-Python-Agent-接入指引.md) | 🔴 历史归档 | 早期剥离 Spring AI 时的切分设计稿；**已知漂移**：文中描述的 `/api/agent/chat`、Python `/chat` 路径、`app.agent.base-url` 配置名、单 `app/graph.py` 与逐 token 流式均已演进替换，**切勿按此文档写新代码**。 |
| [agent-service/.docs/Java-Python-Agent-接入指引.md](../../agent-service/.docs/Java-Python-Agent-接入指引.md) | 🔴 历史归档 | 与根 `docs/Java-Python-Agent-接入指引.md` 同源的历史拷贝，单仓迁移保留。 |
| [agent-service/.docs/Agent-能力深度与演进路线.md](../../agent-service/.docs/Agent-能力深度与演进路线.md) | 🔴 历史归档 | 2026-12-15/16 单 ReAct 阶段的能力评估与多 Agent 讨论稿；其后已演进落地了多 Agent `app/graph1/`、只读/写工具、长期画像与语义记忆、政策回归等能力。 |

### 2.4 前端架构与数据库/基础设施脚本

| 文档/目录路径 | 状态 | 适用范围与已知漂移点 |
|---|---|---|
| [docs/前端架构文档.md](../前端架构文档.md) | 🟡 部分过时 | 前端分层理念（`api.js` 传输层 / `store.js` 域对象 / `components/` 视图层、`sessionStorage` 令牌策略）仍准确；**已知漂移**：§4.3 列出的多条“缺失接口”（如 `GET /api/products/{id}`、`GET /api/auth/me`、`PUT /api/addresses/{id}/default`、`POST /api/orders/preview` 等）及管理后台 `static/admin/`、客服 SSE、秒杀、售后页面后续均已实现。 |
| [docs/前端改造说明.md](../前端改造说明.md) | 🔴 历史归档 | 2026-11 前端去 localStorage / 去假数据重构的变更说明，仅作历史背景。 |
| [docs/sql/](../sql/) | 🟢 权威（幂等 SQL 迁移集） | 各阶段 MySQL DDL/迁移脚本（含最新 `stability_hardening.sql`、`brand_rename_to_shenxingkong.sql`、`product_search_es.sql` 等）。 |
| [docs/docker-compose.kafka.yml](../docker-compose.kafka.yml) / [docs/docker-compose.elasticsearch.yml](../docker-compose.elasticsearch.yml) | 🟢 权威（单项中间件） | 本地单节点 Kafka（KRaft）与带拼音插件的 Elasticsearch 8.17.0 Compose 定义；根目录尚无全栈一键 `docker-compose.yml`（列入 P1 路线图）。 |
| [docs/视觉方案对比/](../视觉方案对比/) | ⚪ 静态设计稿 | 视觉方案对比原型页面，不参与线上运行时构建。 |

---

## 3. 知识库同步维护约定（给后续 AI 的硬规矩）

后续 AI 完成代码修改或任务收尾时，**必须同步检查并更新对应的知识库文档**，避免知识库退化为过时文档：

| 当你修改了以下内容时… | 必须同步更新的知识库文件 |
|---|---|
| 新增/删除/重命名 Java Controller、Python 路由、`/internal/**` 契约、鉴权头、幂等或超时参数 | [02-contracts-and-gotchas.md](02-contracts-and-gotchas.md) +（若影响高频红线）[AGENTS.md](../../AGENTS.md) |
| 调整 LangGraph 图结构（`app/graph1/`）、增删子 Agent、拆分 `node.py`/`tools.py` 或归档 `app/graph.py` | [01-architecture-and-code-map.md](01-architecture-and-code-map.md) + [04-handover-status-and-roadmap.md](04-handover-status-and-roadmap.md) |
| 新增/变更环境变量、依赖版本、本地启动步骤、测试脚本或可观测性指标/端点 | [03-dev-test-and-ops.md](03-dev-test-and-ops.md) + `.env.example` / `agent-service/.env.example` |
| 修改售后政策版本或规则元数据 | 同步三方政策文件 + 跑通 `ci_policy_gate.py` + 核对 [02-contracts-and-gotchas.md](02-contracts-and-gotchas.md) 中的当前基线版本号 |
| 完成 P1 / P2 路线图项，或将当前工作区改动正式提交并开启新阶段 | [04-handover-status-and-roadmap.md](04-handover-status-and-roadmap.md) + [INDEX.md](INDEX.md)（若新增顶层文档如 `README.md`） |
