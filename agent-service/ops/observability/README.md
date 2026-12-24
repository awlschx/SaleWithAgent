# 可观测性接入说明（Python Agent）

## 1. 指标暴露

- 端点：`GET /metrics`（Prometheus text exposition，`prometheus_client`）。
- 端点：`GET /health/alerts`（最近一次进程内滚动窗口告警快照）。
- 端点：`GET /health/policy-index`（政策索引版本/行数/不可用原因，同时刷新指标与告警）。
- 日志：`%(asctime)s %(levelname)s [traceId:%(trace_id)s] %(name)s | ...`。

## 2. 关键指标

| 领域 | 指标（Prometheus 导出名） | 说明 |
|---|---|---|
| 预检 | `agent_after_sale_precheck_total{decision,reason_code,matched_rule_id,policy_version}` | 预检结论、原因码、命中规则、政策版本 |
| 预检 | `agent_after_sale_precheck_missing_fact_total{fact,policy_version}` | 缺失事实（`fact` 为内部路径，仅诊断） |
| 预检 | `agent_after_sale_precheck_duration_seconds` | 预检整体耗时（含 Java 只读预检支撑） |
| RAG | `agent_policy_rag_requests_total{outcome,policy_version}` | `outcome=ok|empty|error` |
| RAG | `agent_policy_rag_rule_hits_total{rule_id,policy_version}` | 命中条款 |
| RAG | `agent_policy_rag_top_score`、`agent_policy_rag_clauses_returned` | 返回分数/条款数 |
| RAG | `agent_policy_rag_duration_seconds{phase}` | `embedding|milvus|total` 分段耗时 |
| 工具 | `agent_tool_calls_total{tool,outcome}`、`agent_tool_duration_seconds{tool}` | 工具成功率/错误码/耗时 |
| Java 调用 | `agent_java_requests_total{tool,method,path,status,error_code,outcome}` | 失败率、40006/40013、超时；`path` 已压成模板 |
| Java 调用 | `agent_java_request_duration_seconds{tool,path}` | 调用耗时 |
| 分路 | `agent_planner_plans_total{goal,tools}`、`agent_planner_tool_selected_total{goal,tool}` | planner 选用的工具组合 |
| 分路 | `agent_planner_invalid_total{goal,reason}` | planner 非法（含参数/未知工具/选错工具信号） |
| 分路 | `agent_planner_routing_mismatch_total{goal,tool,family}` | after_sale 选产品工具、购物目标选售后工具等 |
| 分路 | `agent_turns_total{goal,status,legacy}`、`agent_fallbacks_total{goal,failure_code,stage}` | 轮次与 fallback 率 |
| 分路 | `agent_route_retries_total{route,reason}` | `tool_miss` 等路由重试 |
| 政策索引 | `agent_policy_index_available{policy_version}` | 1=可用；0=当前版本缺失/未加载 |
| 政策索引 | `agent_policy_index_check_duration_seconds` | 健康检查耗时 |

## 3. 跨服务 traceId

- Header 统一为 `X-Request-Id`（与 Java `Common/TraceContext.HEADER` 对齐）。
- 入口：Java `TraceIdFilter` 读取/生成 traceId；`PythonAgentStream`、`PythonAgentReply` 调 Python 时带上 `X-Request-Id`。
- Python `TraceIdMiddleware` 读取并校验（`[A-Za-z0-9._-]{1,64}`，否则生成 32 位 uuid hex），写入 ContextVar 与响应头；
  所有 Python 调 Java `/internal/**` 请求通过 `app.tools._internal_headers` 继续带同一个 `X-Request-Id`。
- 排障示例：按 `traceId` 在 Java 网关日志、Python Agent 日志、Java `/internal` 日志中检索同一条链路；
  Python 日志还记录 `tool=<name> path=<template>`、`rag_metrics query=...` 等结构化键值。

## 4. 告警

- Prometheus 规则：`ops/observability/prometheus/agent_alerts.yml`，覆盖：
  - 政策索引不可用（critical）
  - RAG 空命中率（high）
  - 工具错误率升高（high）
  - fallback 率升高（high）
  - planner_invalid 率（medium）
  - Java 内部接口错误率（medium）
- 进程内告警：`app/alerts.py` + `app/observability.py`，启动时及每隔 `OBS_ALERT_SCAN_S` 检查，日志只输出状态切换
  （`ALERT ACTIVE` / `ALERT RESOLVED`），快照见 `/health/alerts`。可用环境变量：
  - `OBS_ALERT_WINDOW_S=300`、`OBS_ALERT_BASELINE_S=300`、`OBS_ALERT_SCAN_S=30`
  - `OBS_ALERT_MIN_SAMPLES_RAG=20`、`OBS_ALERT_MIN_SAMPLES_TOOL=20`、`OBS_ALERT_MIN_SAMPLES_TURN=10`、`OBS_ALERT_MIN_SAMPLES_PLANNER=10`
  - `OBS_ALERT_RAG_EMPTY_THRESHOLD=0.3`、`OBS_ALERT_TOOL_ERROR_THRESHOLD=0.2`、`OBS_ALERT_FALLBACK_THRESHOLD=0.1`、
    `OBS_ALERT_PLANNER_INVALID_THRESHOLD=0.1`、`OBS_ALERT_SPIKE_DELTA=0.1`

## 5. Prometheus 抓取示例

```yaml
scrape_configs:
  - job_name: agent-service
    static_configs:
      - targets: ["127.0.0.1:8000"]
    metrics_path: /metrics
```
