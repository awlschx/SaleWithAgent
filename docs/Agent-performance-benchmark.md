# SalesWithAgent 性能与故障隔离测试

## 口径

| 指标 | 测量方法 |
| --- | --- |
| Java → Python 轻量 HTTP 延迟 | JDK HttpClient 向真实 SSE 路径发空 JSON；预期 FastAPI 422，20 次预热后采集 300 次。测量 HTTP + 参数校验，不含模型或业务。 |
| Java → Python 真实请求延迟 | Java 发送真实 SSE 请求至收到 Python 响应头的时间。包含 Python 请求预处理；不是纯网络 RTT。 |
| 工具 P50/P95/P99 | Agent executor 真实观测点计时，成功样本按工具分别计算；失败数另报。 |
| LLM 耗时占比 | 每轮 LangChain 模型调用区间取并集（避免并行重复计时），除以 Java SSE 客户端端到端耗时。包含 SDK/网络/流式等待而非供应商纯推理。仅统计有模型记录的成功轮次。 |
| Python 故障时商城成功率 | 在 Python 在线/明确拒绝连接两个阶段，保持 Java 与数据库正常，对相同读接口重复请求，要求 HTTP 200 且业务 code=200。 |
| 并发 Agent 成功率 | 每档并发使用不同测试会话；检查 SSE done.status=SENT、persisted、非空回答、目标工具事件且没有 error。该标准不是答案正确性评测。 |

百分位为 nearest-rank。小样本仅作冒烟，不可当 P99 稳定估计。正式测试每档建议至少 100 个有效样本，根据模型配额调整；记录环境、模型、版本、提示词、温启动状态及限流。每轮可能产生多个真实付费模型请求。不同并发档重复使用测试会话，因此历史上下文会变化；严格复测请按档使用等价的新测试会话和相同数据快照。

## 1. 启动隔离测试环境

使用测试账号、测试数据库以及现有 Java/Python 配置，启动 MySQL、Redis、PostgreSQL 等依赖。不要在生产环境停服或压测。真实 Agent 会将测试消息写入会话，并可能更新会话/记忆状态。仅测试查询类意图，不发起退款、购物车、订单等写操作。模型配置（包括 `DASHSCOPE_API_KEY`）沿用自己的本地配置，不要把密钥写到测试输出或提交 Git。

在项目根目录 `SalesWIthAgent` 下打开两个 PowerShell 窗口，Java 需重新编译以加载计时日志；也可以在 IntelliJ 运行并将完整日志导出为下面的文件。

```powershell
New-Item -ItemType Directory -Force agent-service/data/perf | Out-Null
mvn spring-boot:run 2>&1 | Tee-Object agent-service/data/perf/java.log
```

```powershell
cd agent-service
New-Item -ItemType Directory -Force data/perf | Out-Null
$env:AGENT_BENCH_TIMING = '1'
$env:PYTHONUTF8 = '1'
& .venv/Scripts/python.exe -m uvicorn app.main:app --host 127.0.0.1 --port 8000 --reload 2>&1 | Tee-Object data/perf/python.log
```

Windows 使用项目原来能够正常启动 PostgreSQL Checkpoint 的运行方式；如果 Python 服务无法启动，先修复依赖/配置，不要以降级或假模型结果代替真实测试。Python timing 在未设置 `AGENT_BENCH_TIMING=1` 时关闭；Java 仅记录 `bench-` 前缀 trace 的响应头耗时。日志不新增长文本、token 或业务参数。

## 2. Java → Python HTTP 轻量基线

在 `agent-service` 中执行：

```powershell
java scripts/JavaHttpProbe.java http://127.0.0.1:8000 300 | Tee-Object data/perf/java-http-probe.json
```

预期 422 是刻意触发的无副作用校验响应，不是业务成功率统计。真实调用的响应头耗时等到第 5 步汇总。

## 3. Agent 并发测试（真实模型）

准备独立的测试账号会话，共用一个测试用户也可以，但 conversation_id 必须互不相同；通过 `/api/support/conversations` 查询自己的已存在会话。令牌只放环境变量（从本地已登录的测试账号取得），不需要发送给 ChatGPT。以下为结构示例，必须替换占位 ID；若测试 5 并发，至少准备 5 个会话。

`data/perf/sessions.json` 示例：

```json
[
  {"token_env": "BENCH_TOKEN_1", "conversation_id": 101},
  {"token_env": "BENCH_TOKEN_2", "conversation_id": 102}
]
```

```powershell
# 在运行脚本的终端设置测试账号的 JWT 环境变量，不要将实际值写进文档。
$env:BENCH_TOKEN_1 = Read-Host '测试账号1 JWT'
$env:BENCH_TOKEN_2 = Read-Host '测试账号2 JWT'
& .venv/Scripts/python.exe scripts/perf_benchmark.py agent --sessions data/perf/sessions.json --levels 1 2 --rounds 3 --message '请查询编号为2的商品详细信息，仅查询，不修改任何数据' --expected-tool get_product_detail --output data/perf/agent.json
```

商品搜索压测优先使用 `--catalog-search --expected-tool search_products` 替代 `--message`：脚本直接解析商城响应的 UTF-8 JSON，避免 Windows PowerShell 对商品名的错误转码。每批次另外记录前后 Prometheus 计数器差值，用于区分澄清、路由、计划错误和真实工具执行（仅在隔离测试环境中才可归因）。启用 `AGENT_BENCH_TIMING=1` 的 Python 会同时将 timing-only JSON 日志保存为 `data/perf/python-bench.log`，不必手工导出整份控制台。

确保商品 ID 存在，目标工具适用于问题。可在更多独立会话准备完成后增加 `--levels 1 5 10 20`、`--rounds 20`，并先确认模型调用额度与限流。结果不保存 bearer token 或回复内容。

## 4. 商城故障隔离测试

先运行在线基线：

```powershell
& .venv/Scripts/python.exe scripts/perf_benchmark.py mall --phase online --rounds 100 --output data/perf/mall-online.json
```

仅在隔离测试环境，手动停止 Python（保持 Java、MySQL、Redis 等不变），然后执行：

```powershell
& .venv/Scripts/python.exe scripts/perf_benchmark.py mall --phase offline --rounds 100 --output data/perf/mall-offline.json
```

默认查询 `/api/categories`、`/api/products?page=1&size=10`，可以用 `--paths` 指定其他只读公开接口。程序会判断 Python 状态是否符合阶段：明确拒绝连接可判为离线；Windows 本机连接超时必须再确认监听端口确实不存在才能判为离线；单纯超时、权限错误或端口检查失败不当作宕机。测试后重新启动 Python，再运行在线基线以验证恢复。

## 5. 汇总

```powershell
& .venv/Scripts/python.exe scripts/perf_benchmark.py summarize --results data/perf/agent.json --java-log data/perf/java.log --python-log data/perf/python.log --output data/perf/summary.json
```

若使用自动 Python 计时文件，可将 `--python-log` 指向 `data/perf/python-bench.log`。如果尚未获取 Java 日志，可省略 `--java-log`，此时真实 Java 上游响应头样本会明确报告为缺失。

若日志不是 UTF-8，按实际编码指定 `--log-encoding`。检查 summary 中工具样本数、模型观测轮数和真实上游样本数；缺失为 `n: 0`，不可当作 0 ms。结合 `java-http-probe.json`、`mall-online.json`、`mall-offline.json` 报告全部五项数据。

## 离线脚本检查

```powershell
& .venv/Scripts/python.exe scripts/test_perf_benchmark.py
```

仅检查统计、SSE 成功判定和模型计时回调逻辑，不属于端到端实测。
