# Agent 服务 · 完成步骤清单

> 口径：2026-12-14 代码快照（Python `C:\agent-service`、Java `C:\SalesWithAgent\SalesWIthAgent`、前端 `static/js|css`）；2026-12-15 复核文档并清理残留；2026-12-16 多 Agent `app/graph1` 起步；2026-12-19 graph1 编译并接入流式、接入 checkpoints（独立 Postgres）与 HITL 审批门（`chat.py` 同步路径未改）；2026-12-20 新增订单/售后客服只读工具（Java `/internal` 只读接口 + Python graph1 注册/证据/校验/prompt/测试）；2026-12-20 新增 Java 售后 v1 与前端售后页面（详见 §3.9）；2026-12-20 新增 Python 售后政策规则引擎 + 政策 RAG + 售后工具（详见 §3.10）；2026-12-21 扩展售后进度查询工具、订单售后摘要与 AS-003 进行中售后预检（详见 §3.10 与 12-21 变更记录）；2026-12-21 新增售后政策回归金标集与批量回放评测（Policy Regression，见 §3.10 与 CLI `scripts/eval_after_sale_policy.py`）。
> 配套设计文档：[Java-Python-Agent-接入指引.md](./Java-Python-Agent-接入指引.md)
> 能力深度评估与演进路线：[Agent-能力深度与演进路线.md](./Agent-能力深度与演进路线.md)（2026-12-15 新建：决策/工具面/工具深度/记忆/评测/数据供给六个浅层维度；2026-12-16 追加 §10：StateGraph 手写层次、state 粒度/拆分、多 Agent 形态与角色规划）
> 维护约定：每次改完代码同步更新本文件（现状盘点 / 未闭环 / Step 状态 / 变更记录）。

---

## 0. 当前结论（TL;DR）

- **主链路已通**：`M1–M4` 运行验证过；`M5` SSE 三端（Python / Java 透传 / 前端）代码与单测已完成，真实环境端到端待联调；`M6` 评价/详情工具代码落地、端到端待验。
- **商品库已换新（12-14 `products_seed_2000.sql`：2000 条 / 40 品类 / 商品名唯一）**：prompt v5 与 `search_products.category` 枚举（40 品类）已按新库对齐，N5 建库脚本已做卫生化（校验/暂存切换/清理残留）；但 MySQL 导入、Milvus 重建、旧金标重写与重跑尚未做，**N4 阈值仍无标定**（旧 N7/N8 结论基于旧 36 款库，需按新库复测）。
- **可信度**：B8 编造守卫已改成**溯源判定**（本轮工具结果 ∪ 焦点 current/prev ∪ 历史展示过的商品；prompt v3 起允许引用已展示商品，当前 v5）。同步路径仅 `is_fabricated` 硬失败，流式仅 `ungrounded_claims` 才 `reset`。
- **近期补齐**：B4（LLM/embedding 超时 + 整轮预算 45s）、N3（回表校验）、N5（建库脚本重写 + 残留清理）、类别枚举/提示词对齐新 40 品类库、`get_product_detail` 完善；单元/冒烟自检全绿，真实环境端到端仍待联调。
- **多 Agent `graph1` 已接入流式（2026-12-19）**：`app/graph1/graph.py` 编译 prepare→parser→planner→approval_prompt→approval_wait→executor→verify_evidence→responder→verify_answer→finalize（含 clarify/fallback）图；`app/routes/stream.py` 已改用 `app/graph1/runtime.py` 的编译图（只转发 responder 的 `AIMessageChunk`，终态读 `final_status`，焦点由 finalize 落盘）；**同步 `/agent/chat` 与 `chat.py` 本轮按要求未改，仍走旧单 Agent**。
- **Checkpoints + HITL（2026-12-19）**：会话级 `thread_id=conversation:{conversation_id}`；生产 checkpointer 为独立 Postgres（`langgraph-checkpoint-postgres` / `AsyncPostgresSaver`，ENV `CHECKPOINT_DB_URL`，本地专用集群 `data/pg_checkpoint` 127.0.0.1:55432，库 `agent_checkpoints`；`.env` 已加本地 DSN，生产设 `APP_ENV=production` 强制 DSN）；`planner → approval_prompt → approval_wait(interrupt)` 审批门：**当前三个只读工具默认不触发**，未来副作用工具登记 `SIDE_EFFECT_TOOLS` 或临时用 `APPROVAL_REQUIRED_TOOLS` 配置；用户下一条消息通过 `Command(resume=...)` 恢复并写回 `HumanMessage`，取消走 `CANCELLED` 终态；DB 仍是聊天历史权威，已有 checkpoint 的普通新一轮只追加新用户消息（新 thread 用 DB 历史初始化）。
- **订单/售后客服只读工具（2026-12-20）**：Java 新增 `/internal` 只读接口（订单列表/详情、我的券/可领券、订单试算、评价原文、购物车、收藏、地址；订单详情/地址手机号统一 `PhoneMaskUtil` 脱敏，`PythonAgentInterceptor` 改为鉴权通过后才写 `UserContext`）；Python `app/tools.py` 新增 9 个只读工具，graph1 扩展 goal/tool/evidence/校验/兜底与 prompt（parser_v2/planner_v2/responder_v2）；**物流轨迹、售后单（退款/退货/换货）、人工工单数据域不存在**，`after_sale` 目前只说明能力边界，不编造、不承诺动作。
- **仍不可作决策依据**：金标评测数字（retrieval 90% / e2e 85%）受 Step C2 口径缺陷影响，未修口径前不要调阈值。
- **P0 未闭环**：B3（会话归属校验）、B5（status 契约错位 + 兜底文案入库）；B6（`.env` 暂存 / 无 `.gitignore`）已随 2026-12-24 单仓迁移闭环。
- **单仓迁移（2026-12-24）**：Python 服务已从独立目录 `C:\agent-service` 迁入 Java 仓的 `agent-service/` 子目录，原独立 `.git` 已移除（仓库外保留备份）；GitHub 政策门禁并入根 `.github/workflows/policy-governance.yml`，不再需要跨仓变量/Token；`.docs/` 目录按约定保留。

建议推进顺序：**B6 → 导入新 seed + 重建 Milvus → Step C2 评测口径 → N7 / N8 数据供给/复测 → 重跑金标定 N4 → B3 / B5 → Step E / F / H**。

---

## 1. 现状盘点

| 模块 | 状态 | 代码证据 | 缺口 |
|---|---|---|---|
| 入口链路 | ✅ | 前端 `/api/support/**` → Java `SupportController` → `SupportServiceImpl` → `PythonAgentReply` → Python `app/routes/chat.py`；Java 仓已无 `/api/agent/chat` Controller，不影响主线 | — |
| M1 打通管道 | ✅ 运行验证 | `Agent/PythonAgentReply.java` → `app/routes/chat.py` → `SupportServiceImpl` 落库 | — |
| M2 qwen 单轮 | ✅ | `app/llm.py`：qwen-plus，`temperature=0.3`，`timeout=LLM_TIMEOUT_S`（默认 20s）+ `max_retries=LLM_MAX_RETRIES`（默认 1）；`app/turn_budget.py`：整轮预算 `TURN_BUDGET_S`（默认 45s）；`prompts/system.py`：**PROMPT_VER=v5**（综合百货/40 品类对齐 + 禁止枚举外 category） | 无（B4 已补齐） |
| M3 工具回调 | ✅ | `app/tools.py`：`search_products`（向量阶梯 + N3 回表校验 + 惰性 SQL 兜底；`category` 枚举 = 新库 40 品类）、`get_review_summary`、`get_product_detail`（12-14 完善：异常兜底/响应校验/详情格式化/焦点补全） | `get_review_summary` 对 200 空 data 仅当空对象；`scene` 未进 Milvus filter |
| M4 多轮记忆 | ✅ | `app/get_history.py`（降级状态机）；Redis 焦点 `focus:{conv}`；`focus_middleware.py` 注入 system；`save_focus.py` 从最终回复推导 + Lua CAS 写入 | 历史污染未过滤（B5）；无 token 预算/摘要（Step E）；CAS 不防同快照并发丢更新 |
| M5 流式 | 🟡 三端代码完成，端到端待联调 | Python `app/routes/stream.py`；Java `Agent/PythonAgentStream` + `POST /api/support/conversations/{id}/messages/stream`；前端 `api.js::streamSupportMessage` + `SupportView.js` 事件驱动 | 真实环境联调、首字 <2s 实测、并发/断线压测 |
| M6 评价/详情 | 🟡 代码落地，端到端待验 | `get_review_summary` → `GET /internal/products/{id}/review`；`get_product_detail` → `GET /internal/products/{id}` | 未连真实 Java 验证；评价无 grounded 摘要 |
| 向量库 | ✅ 已建库（旧库） | `app/create_product_milvus.py` + `data/milvus.db`（Milvus Lite / text-embedding-v4 / 1024 维）；Java `GET /internal/products/all` 分页（`items/hasMore/nextCursor`）；N5 重写后暂存切换/失败回滚/中断恢复已就绪 | **新 seed（2000 条/40 品类）尚未导入 MySQL、尚未重建 Milvus**；Milvus 只存 id/vector/price/category，**不存 name** |
| 向量在线召回 | ✅ | `tools.py`：embed → `asyncio.to_thread(_run_ladder)`（L0→L1→L2→L3）→ `rebackSearch` 回表；回表失败/空 data 走 SQL | N4 / N2 错映射盲区 |
| 编造守卫（B8） | ✅ 已改为溯源判定（2026-12-14） | `save_focus.py::known_products / ungrounded_claims / fabrication_problems / is_fabricated / retry_reason`；流式 reset reason `ungrounded_claims`；prompt v5（v3 起允许引用已展示商品） | 上下文可能复述过期价格/旧脏历史（见 B8 残留） |
| 订单/客服只读工具（2026-12-20） | 🟡 Python 代码+单测完成，真实 Java 端到端待联调 | `app/tools.py` 新增 9 个只读工具 + `_parse_java_json_result`；Java `InternalController` + `InternalQueryService` + 脱敏 VO；`scripts/test_service_tools.py` 全绿；详见 §3.8 | 订单表无物流字段、无售后单/退款表、无人工工单；planner 步骤间不能传值（`preview_order.coupon_id` 无法同轮引用 `get_my_coupons` 结果）；同步 `chat.py`/旧 `app/graph.py` 未接入新工具 |
| 多 Agent（graph1） | 🟡 图已编译并接入流式；checkpoints/HITL 已验证；端到端待联调 | `app/graph1/{state,intent,plan,node,graph,runtime,failure_code}.py`；`stream.py` 使用 graph1 runtime；`prompts/system.py` 的 `PARSER_PROMPT/PLANNER_PROMPT/RESPONDER_PROMPT`（parser_v2/planner_v2/responder_v2，12 工具）；`approval_prompt/approval_wait` 为 HITL 审批门；`runtime.py` 接 `AsyncPostgresSaver` | 真实模型结构化输出/流式 token 联调；HITL 审批门仅对 configured/副作用工具生效（当前 12 个只读工具默认自动通过）；checkpoint 清理/TTL（`aprune`/保留策略）未做；checkpoint 与 DB 历史在超时/取消后的不一致自愈未做；同步 `chat.py` 仍走旧单 Agent；旧流式守卫分支暂保留做测试/回滚兼容 |

**跑通的边界**：同步路径 `POST /api/support/conversations/{id}/messages` 与流式路径 `POST .../messages/stream` 均经 JWT 拦截器；`/internal/**` 只给 Python 内部回调。

---

## 2. 未闭环问题（按优先级）

### P0 · 安全与契约

#### B6 `.env` 进 git 暂存区（已闭环，2026-12-24 单仓迁移）
- 已处理：`.env` 从原暂存区移除（本地保留、不提交）；新增 `agent-service/.gitignore`（`.env`、`.env.*`、`.venv/`、`__pycache__/`、`data/`、`*.log`、`.idea/`、`.jbeval/`、`.acl-repair/`、报告 JSON，例外 `!.env.example`），根 `.gitignore` 补充 `agent-service/data/`；新增 `.env.example`（只列 key 名，不含值）。
- 目录已迁入 `C:\SalesWithAgent\SalesWIthAgent\agent-service`，原独立 `.git` 已移除并在仓库外保留备份。

#### B3 会话归属不校验（越权读，未闭环）
- 已做：`PythonAgentInterceptor.preHandle` 设置 `UserContext`；`afterCompletion` 已 `clear()`。
- 未做：`InternalTokenService.identify()` 只比对 token、`userId` 参数未使用；`SupportRepository.getMessages()` 与 `getAgentContexts()` 只按 `conversation_id` 查，无 `user_id` 过滤；拦截器里会话归属比对代码被注释掉。
- 商品搜索等公共接口不需要归属校验；会话读写/上下文需要。

#### B5 失败状态契约 + 兜底文案污染历史（未修）
- Python `chat_response` 带 `status`（`SENT`/`FAILED`），Java `PythonAgentReply.ChatResp` 收下后丢弃，无条件 `setStatus(PENDING_HUMAN)`；`agent_messages` 表无 status 列，失败兜底“助手暂时不可用”仍按普通 assistant 消息落库，下一轮注入历史后模型会学舌。
- 流式路径 Java 的兜底落库同样走 `insertReply`（忽略 `status`），问题一致。
- `search_products` 的宽 `except` 把 Milvus/HTTP 异常统一成“商品检索暂时不可用”正常文本，同样会入历史。

### P1 · 质量与数据

#### B8 编造守卫（口径已改，残留见下）
- 事故来源：cid=2“彰显气质”——`tools=[]` 却列了 5 件商品，id 全真实但 4/5 商品对不上，还编了详情页/销量字段；来源是历史对话记忆。
- 现行口径（2026-12-14）：
  - `known_products(msgs, focus)` 可信来源 = 本轮 `search_products` 工具结果 ∪ `focus.current/prev` ∪ **历史 assistant 回复里的商品声明**（严格行 + 宽松 `id=123` / `123｜` 形式；**不含正在校验的最终回复**）；
  - `ungrounded_claims(reply, known)`：回复里出现的 id 必须在 `known`；严格商品行价格必须与 known 一致；无 id 的价目列表须能对上 known 的商品名或价格；否则返回 `unknown_id:xxx` / `price_mismatch:xxx` / `ungrounded_price_list`；
  - `is_fabricated(response, focus)` 基于上述；`fabrication_problems()` 给日志用；`retry_reason(response, buying_intent, focus)` 返回 `ungrounded_claims` 或仅提示性的 `tool_miss`；
  - 同步路径 `chat.py` 重试一次，仅仍 `is_fabricated` 时回 `FAILED` 兜底；流式路径仅在 `is_fabricated` 时发 `reset(reason=ungrounded_claims)` + `done(FAILED)`，不落焦点；
  - prompt 升 **v3**：允许引用会话状态/历史里展示过的商品（id、名称、价格逐字一致），新需求仍需调工具。
- 残留 / 待拍板：
  - 历史展示来源把**修复前的旧脏回复**也视为可信（如 cid=2 的旧错回复）；若要过滤需按 id/价格回表或 Milvus 再核验；
  - 上下文可复述**过期价格/库存**（焦点 TTL 30min、历史更早）；如需新鲜度，按 TTL 限制来源或对价格类问题强制核验；
  - 流式无自动重试（已发 token 不可撤回），所以流式里真实编造只会被 reset 兜底；同步路径有重试可救回。

#### N4 阈值无依据
- 线上 L0 阈值 `0.30`（12-09 由 0.4 手改）、N2 的 L2 `0.20` 也是拍的；`_probe_ladder.py` 错类目商品 top1=0.556 → 0.3 只是“能召回”下限，不是相关度门槛。
- 等 Step C2 口径修好、能区分阈值效应与环境漂移后一起标定。

#### N7 SKU 洪水（旧库 2026-12-10 实测；新 seed 待复测）
- 旧 `_catalog.json`：**2016 SKU / 36 款式，平均一款 56 个 SKU**；top5 常是同一款的不同 SKU。
- **2026-12-14 新 seed（`products_seed_2000.sql`）：2000 条 / 40 品类 / 商品名全局唯一**，旧“36 款各 56 SKU”结构不再成立；需导入 MySQL + 重建 Milvus 后复测 top5 是否仍有款式重复。
- `test1.py` 仍保留按名称去尾号折叠的临时口径。

#### N8 目录缺品类（旧库 2026-12-10 实测；新 seed 部分解决）
- 旧目录缺 `围巾/香水/月饼/项链/口红/冰袖/魔方/拼图/摆件/老花镜/按摩/手表` 等；抽象需求只能撞最近邻。
- **新 seed** 已新增 `口红/智能手表/机械手表` 等品类（共 40 品类），但仍没有 `围巾/香水/项链/月饼` 等；prompt v5 与工具示例已只引用新库真实存在的品类（口红/面霜/零食、咖啡豆/茶叶、T恤/牛仔裤），缺失品类由模型按规则如实回“暂无”。
- 旧金标里依赖旧目录的断言（如 `ids("保温杯", pmax=200)`）需按新库重写后再评。

#### 其他工具面
- 工具回调 `search_products` 里 `scene` 只进 SQL payload，**未进 Milvus filter**（Milvus 集合无 scene 字段）。

#### 订单/售后客服数据缺口（2026-12-20 明确）
- **物流**：`orders` 无物流公司/运单号/轨迹字段，只有状态 + `ship_time/receive_time`；只能答状态与时间，不能答“到哪了/哪家快递”。
- **售后**：无退款/退货/换货/售后单表与状态机，`after_sale` 目标只能说明能力边界（引导订单页/人工客服），不查进度、不承诺办理。
- **转人工/工单**：`SupportRepository` 只有会话/消息表，没有人工坐席/工单状态，转人工工具不是只读接口能解决的。
- **planner 步骤间不能传值**：`preview_order.coupon_id` 只能来自用户原话/历史里明确出现的用户券 id，不能同轮先 `get_my_coupons` 再自动引用结果；需要时后续引入结构化 artifact / 两阶段流程。

### P2 · 工程化基线（Step H，未做）
- `requirements.txt` 未锁版本（fastapi/langchain/pymilvus 裸版本）→ 锁版本或 `pyproject.toml` + uv；
- 配置 `os.environ[...]` 裸取 → `pydantic-settings` 启动即校验；
- `chat.py` 仍有 `print` 调试与循环打印全部消息；`chat.py:55-66` 注释掉的旧上下文代码、`http_client.py:4` 注解残留；
- `main.py` lifespan 已有（Milvus 预热/关闭、Redis、HTTP client 收尾），Redis 初始化失败无降级策略；
- 缺 `pytest` + `respx` 假 Java 契约测试（槽位、上下文为空/降级、Java 4xx/5xx、回表失败、空 data）。

---

## 3. 已完成的关键改动（按主题）

### 3.1 向量召回与 N2 阶梯
- `app/search_ladder.py`（策略）+ `tools.py::_run_ladder`（I/O）：
  - L0：category + 价格 + 阈值 0.30 + limit 50；
  - L1：去掉 category；L2：阈值 0.30→0.20；L3：limit 50→200；
  - 每级只放宽一项，**价格任何一级都不放宽**；单次调用总预算 4s；
  - 每级 warning 日志 + `stats_text()` 接进 `eval.py` 汇总；降级结果带提示文案；
  - `select()` 兼容 `[]`/`[[]]`（修掉 `hits[0]` IndexError）。
- 探针 `scripts/_probe_ladder.py`（真实商品向量，不依赖 embedding API）：
  | 场景 | 结果 |
  |---|---|
  | 类目正确 | L0 命中，top1=1.0 |
  | 类目值不存在（真零命中） | L0 空 → **L1 命中** |
  | 价格不可能（≤1 元） | 四级全空，价格未放宽 |
  | 类目错但库里有货 | L0 返回 20 条无关商品，不降级（**盲区**） |
- N1：删掉每轮 SQL 预检，改为回表失败才打（SQL 路只返回 5 条且带库存字段，口径与向量路不同）。
- N6：Milvus 同步检索改 `asyncio.to_thread`；`app/milvus.py` 加锁并拆 `preload_milvus/close_milvus`；`main.py` lifespan 预热。
  - 遗留：默认线程池与工具共用；`to_thread` 不可取消，靠 pymilvus `timeout=3.0`；Milvus Lite 单文件单进程锁；不引入实验性 `AsyncMilvusClient`。
- **N3 回表响应校验 ✅（2026-12-14）**：`tools.py::_parse_java_result` 统一解析 Java `{code,message,data}`：
  - 非 200 / 非 JSON / body 非对象 / `code` 非 200·0 / `data` 为 null 或非字符串 → 判上游异常；
  - **200 且 `data` 为空串/纯空白 → 判回表无数据**（不再把空壳返回给模型）；
  - 以上情况 + 回表传输异常（httpx 错误）都统一记 WARNING 并退回 SQL 兜底（`payload` 原样）；
  - SQL 兜底同样校验：非 200 → `商品搜索失败（HTTP x）`；200 但契约异常 → `商品搜索失败（上游返回异常）`；200 且空 data → `没有找到符合条件的商品。`（区分“没找到”与“上游挂了”）；
  - 探针：`scripts/test_n3_reback.py`（解析器 8 种响应 + 正常回表 + 空/空白/null/非字符串/坏 JSON/code 非 200/网络异常 → 兜底 + 无结果/上游异常分流）全绿。

### 3.2 会话焦点（focus）
- 推导：只记**用户可见且真实存在**的 id —— 从最终 AI 回复解析（严格行 + `id｜`/`id=` 兜底），与本轮 `search_products` 工具结果取交集；并行多路合并去重；`prev` 一轮只轮转一次；回复无商品行时保留旧 current。
- `last_mentioned_id` 只接受 `current/prev` 中用户见过的 id（拒绝幻觉 id）。
- 写入：Redis Lua CAS（`last_turn_id` 大的赢）；脚本不可用降级普通 `SET`；再失败返回 False 且**不抛**（缓存故障不拖垮整轮）。
- 幂等：同 `turn_id` 重复推导直接返回旧值；`turn_tool_results` 空序列不再 `max()` 抛错。
- 已知残留：CAS 只防“旧覆盖新”，不防两份同快照并发写的丢失更新（彻底解需会话级串行化）。

### 3.3 SSE 流式（三端）
**Python** `POST /agent/chat/stream`（`app/routes/stream.py`）：
- 事件：`start / tool / token / reset / done / error`，`id` 递增；
- **`messages` 流模式只转发模型消息（`AIMessage`/`AIMessageChunk`）**；LangGraph 同时发出的 `ToolMessage`（工具结果/工具报错）不再当 token 转发（12-14 修，否则会把「检索方向… / id｜名称｜价格元 / Error invoking tool…」喷进用户气泡）；
- 心跳 15s（`: ping`）、整轮预算 `TURN_BUDGET_S`（默认 45s，从请求进入起算并扣除取焦点/历史耗时；`wait_for` 等待上限取 `min(心跳, 剩余预算)`，不会晚一个心跳才报超时）、有界队列背压；
- 流结束用 `fabrication_problems(response, focus)` 校验，命中发 `reset(ungrounded_claims)` + `done(FAILED)`，不落焦点；其余才落焦点（CAS，在 `done` 前）；
- 异常只发 `error` 帧、不掐连接（200 已发出不能改状态码）；`tool_miss` 只告警（可能只是引用上下文的合法回答）。

**Java** `POST /api/support/conversations/{id}/messages/stream`（`SupportController` → `SupportServiceImpl.sendMessageStream` → `Agent/PythonAgentStream`）：
- 用户消息在请求线程先落库；流线程恢复 `UserContext`/MDC traceId（ThreadLocal 不跨线程）；
- JDK `HttpClient` **必须 HTTP/1.1**（默认 HTTP/2 发 `Upgrade: h2c`，uvicorn 读不到 body → FastAPI 422）；
- 逐帧读 Python SSE 原样转发（含 `: ping`）；Java 追加 `meta`（`userMessage`，流首）与 `persisted`（`reply`，在 `done` 前）；
- 收到 `done`：解析 content → `insertReply` 落库 → 发 `persisted` → 转发 `done`；
- 上游非 200 / 断流 / 提前 EOF：发 `error` + 落兜底“助手暂时不可用，请稍后再试。”+ `persisted`；
- 客户端断开：停止写但继续读完上游到 `done` 落库；
- `WebMvcConfig.configureAsyncSupport` 默认超时 330s；
- **`src/main/resources/spring.properties` 必须设 `spring.http.response.flush.enabled=true`**（Spring 7 `ServletServerHttpResponse` 默认 `flushEnabled=false`，`getBody()` 返回 `nonFlushing` 包装，`flush()` 空操作 → 帧攒到响应结束才发，表现为“无流式”）；
- 非 200 时记录 Python 响应体（含 FastAPI detail）。

**前端**（只改 `src/main/resources/static`）：
- `api.js::streamSupportMessage`：`fetch` + `ReadableStream`（EventSource 只支持 GET、不能带 Bearer 头）；空行切帧、解析 `event/data/id`、忽略 `: ping`；`meta.userMessage`/`persisted.reply` 映射为视图模型；非 2xx 抛错（401 触发 `Auth.onUnauthorized`）；
- `SupportView.js::dispatchMessage` 事件驱动：`meta` 替换本地用户消息 → `tool` 显示“正在检索商品…” → `token` 追加（占位气泡 `streaming`）→ `reset` 清空 → `persisted` 替换占位为落库消息 → `done` 收尾；`error` toast；流中隐藏复制/引用按钮并显示光标；
- 失败分支：`meta` 前失败标用户消息 `FAILED`（可重试）；`meta` 后断流保留已展示内容并收尾/补失败气泡；
- 流控制器存模块级 Map，`beforeUnmount` 统一 abort；`pages.css` 加光标/提示样式；旧同步 `sendSupportMessage` 保留回滚，`SupportDemo` 不变。

**已知取舍**：流式不做自动重试；Java 透传是阻塞 MVC 流（每连接一个异步线程，高并发需虚拟线程/WebFlux）。

### 3.4 评测与实验
- 金标 20 条（约束型/语义型/模糊约束型），`scripts/eval.py` 双层，`scripts/eval_result.csv`。
  - 2026-12-09 两轮：retrieval 18/20=90%（两轮一致）；e2e 17/20=85%、16/20=80%；retrieval 均值 366–593ms，e2e 均值 7886–8496ms / p50 6460ms。
  - **数字不可作决策依据**（见 Step C2）。
- 抽象 query A/B 实验 `scripts/test1.py`（14 条，`--show`/`--score`/`--selftest`）：
  - A 原句直接检索 vs B qwen 改写 1–3 个词后多路合并，均走 L0；
  - 实跑 A 平均 top1=0.448 / B=0.615，空结果 0/0，重叠 0.4/5，延迟 296ms vs 1603ms；
  - 发现 N7/N8；结论：当前语料（36 款、缺目标品类）下无法判定改写是否值得；
  - 修正：商品名从 `_catalog.json` 补（Milvus 未存 name）；top-k 按款式折叠；新增 `A_cands/B_cands`；待按新口径重跑。

### 3.5 商品库换新与提示词对齐（2026-12-14）
- 新商品种子：`C:\Users\aswe\Documents\deepseek-harness\default-workspace\products-seed\products_seed_2000.sql`
  —— 2000 条、商品名全局唯一、**40 个品类**（数码/家电/服饰鞋包/美妆个护/食品/家居/母婴宠物），价格 20–18519 元；
- `tools.py`：`ProductCategory` 枚举改为 40 个真实 category（与 seed 一致）；`search_products.category` 使用该枚举；
  Field 说明改为“必须从枚举选，用户只说大类时留空、拆 2–3 个具体品类 query 并行”；
  docstring 场景示例改为真实存在的品类（口红/面霜/零食、咖啡豆/茶叶、T恤/牛仔裤；不再出现香水/项链/“→服饰/→数码”）；
  新增 `SearchProductsInput`（args_schema）：JSON Schema 仍给模型 40 品类枚举，但 `field_validator(mode="before")` 把模型偶发的枚举外值（如 `跳绳`、`服饰`）归一化为 `None` 并打 WARNING，**不再抛 Pydantic 校验错误**（此前 ToolNode 会把 `Error invoking tool ... Please fix the error and try again.` 喂回模型并打断整轮）；函数体对直接调用再做一次防御；
- `prompts/system.py`：**SYSTEM_V5（PROMPT_VER=v5）**，`graph.py` 切到 v5（v4 的增量：`category` 必须严格取枚举值，禁止传枚举外的值；枚举里没有的方向 category 留空用 query 检索/跳过并如实说暂无，禁止编造该品类商品）：
  - 工具纪律：综合百货品类以 category 枚举为准；大类不硬填 category，多路具体品类检索；
  - 数据纪律：规格/评价/销量/库存各自的合法来源；
  - 格式示例价格区间改为 49–2999 元（占位）；
- `prompts/blocks.py`：focus 注入规则与 v3–v5 溯源口径对齐（已展示商品可引用作答、id/名/价逐字一致；新选购需求仍需 search_products）；
- `save_focus.py` 头部注释示例改为 口红/面霜/零食；
- 测试：`scripts/test_prompt_catalog.py`（40 品类枚举 = seed、示例不引用缺失品类、PROMPT_VER=v5、未知 category 归一化、focus 规则一致）全绿；`scripts/test_sse.py` 新增"ToolMessage 不进入 token"用例；
- **待办**：把新 seed 导入 MySQL → 重建 `data/milvus.db`（`create_product_milvus.py`）→ 按新库重写旧金标并重跑 `eval.py`/`test1.py`。当前 `data/milvus.db` 仍是旧 36 款库，新的 40 品类检索要在重建后才生效。

### 3.6 超时与整轮预算（B4 ✅，2026-12-14）
- `app/llm.py`：`ChatOpenAI` 显式 `timeout=LLM_TIMEOUT_S`（env，默认 20s）、`max_retries=LLM_MAX_RETRIES`（env，默认 1）——之前未设，SDK 默认超时过长；SDK 重试也被限次。
- `app/tools.py`：`OpenAIEmbeddings` 显式 `timeout=EMBED_TIMEOUT_S`（默认 10s）、`max_retries=EMBED_MAX_RETRIES`（默认 1）。
- 新增 `app/turn_budget.py`：`TURN_BUDGET_S`（env，默认 45s，必须小于 Java 同步 `readTimeout=60s`，给落库/转发留 15s 余量）、`new_deadline/remaining`、`is_timeout_error`（识别 `TimeoutError`、httpx 超时、包装的 `APITimeoutError`）。
- 同步 `chat.py`：预算从请求进入起算（含取焦点/上下文）；`_invoke_agent` 用 `asyncio.wait_for(remaining)`；首轮/重试都受同一 deadline 约束；超时统一回 `本轮响应超时，请稍后再试。`（`FAILED`），其他上游异常回 `助手暂时不可用，请稍后再试。`（`FAILED`，不再让 FastAPI 500）；`tool_miss` 重试失败/超时时回退首轮合法回答；`ungrounded_claims` 重试失败不返回首轮。
- 流式 `stream.py`：`max_seconds` 默认取 `TURN_BUDGET_S`，`chat_stream` 从请求进入计时并传剩余预算；超时/LLM 超时发 `error` 帧（`本轮响应超时，请稍后再试。`），`finally` 取消 pump（`to_thread` 里的 Milvus 线程不可取消，但有 pymilvus `timeout=3s` 兜底）。
- 外层其他超时保留：取历史 3s、Redis socket 0.3s、工具 5–10s、Milvus 3s、ladder 4s；Java 侧 60s 同步 / 330s 流式异步仅作最后防线。
- 测试：`scripts/test_budget_timeout.py`（LLM/embedding 超时配置、超时异常识别、同步 0.2s 预算 0.20s 返回超时 FAILED、上游异常 FAILED、流式预算 0.2s 发 start+error(超时)、心跳不受影响）全绿；其余回归全绿。

### 3.7 N5 建库脚本卫生（✅ 2026-12-14）
- `app/create_product_milvus.py` 重写：
  - 删掉无关依赖 `llm.default_plugins.openai_models.OpenAIEmbeddingModel`，删掉 `print(items/texts/vectors)` 等调试输出，全部改 `log`；
  - 分页拉取 `GET /internal/products/all`：校验 HTTP 非 200 / 非 JSON / `code != 200` / `data` 非对象 / `items` 非列表 / `hasMore` 非布尔 / `hasMore=true` 但 `nextCursor=null` / 空 items + hasMore / 游标不前进 / 跨页重复 id / 字段(id/name/category/price)非法 / 空库，全部 `BuildError` fail-fast；
  - **0 条商品拒绝重建**，避免上游异常把现役集合清空；
  - 向量文本修正为 `name + category + spec`（Java 现在返回 `spec` 字符串，旧脚本取 `specs` 恒为空；同时兼容旧的 `specs` 列表）；
  - 全部向量化成功并校验向量条数/1024 维/NaN/Inf 之后才写库；
  - 暂存集合 `products__staging` + row_count 校验 + 换名切换（`products`→`products__backup`→`products__staging`→`products`，删备份）；写暂存/校验/切换失败清理暂存并回滚备份；支持上次中断遗留备份自动恢复、遗留 staging 清理；`main()` 成功返回 0 / 契约失败 1 / 缺配置 2；
  - embedding 客户端带 `EMBED_TIMEOUT_S=10` / `EMBED_MAX_RETRIES=1`。
- 清理残留：删除 `app/test.py`、`app/node.py` 与遗留旧演示库目录 `app/milvus_demo.db/`（2026-12-15 复核后清理；`app/milvus_demo.db` 不参与业务与建库）。
- 测试：`scripts/test_create_milvus.py`（分页/15 类契约异常/向量化校验/暂存切换/回滚/中断恢复/main 退出码）全绿。

### 3.8 订单/售后客服只读工具（✅ Python 代码+单测 2026-12-20；Java `/internal` 接口由用户侧实现）
**定位**：从“只读导购助手”扩到“可查订单/券/购物车/收藏/地址/评价原文的客服助手”；仍全是只读工具，写操作（取消订单、改地址、售后申请）等 B3/B5 与权限/幂等/审计就绪后再开。

**Java 新增只读接口（已实现）**：
- `GET /internal/orders`：`status` 默认 `all`，`page` 默认 1，`size` 默认 5、>20 截断；在 `getOrders(userId,status)` 结果上内存分页；列表项不返回 `addressSnapshot/id/userCouponId`。
- `GET /internal/orders/{orderNo}`：复用 `getOrderDetail` 归属校验（不存在/非本人抛 `ORDER_NOT_FOUND=40006`）；返回 `orderType/shipTime/receiveTime/userCouponId/items`，`addressSnapshot` 变为 `{name,phoneMasked,region,detail}`。
- `POST /internal/orders/preview`：请求体 `OrdersDTO`，委托 `previewOrders`（只读事务，不落库不核销）。
- `GET /internal/coupons/mine`：`status` 默认 `all` 并归一为小写，`ok/dead` 规则仍在 Repository SQL；`GET /internal/coupons/available`：`CouponsTemplateVO` 加法扩展 `validDays/totalStock/claimedCount/remainingStock`（剩余数在 `CouponsServiceImpl` 计算）。
- `GET /internal/products/{id}/reviews`：复用 `getProductReviews`，`size` 上限 10、支持 `rating`；只返回 `id/productId/rating/content/spec/usefulCount/updateTime/images`（去掉 `userName/avatar/useful`；`images` 目前固定 `[]`）。
- `GET /internal/cart`、`/internal/favorites`（字段裁剪）、`/internal/addresses`（只返回 `phoneMasked`）。
- `PhoneMaskUtil.java` 统一脱敏（11 位 -> `138****5678`）；`PythonAgentInterceptor` 改为 **token 校验通过后** 才 `UserContext.setUserId`，避免鉴权失败时 ThreadLocal 残留串用户；新接口统一 `UserContext.requireUserId()`（`X-Internal-Token` + `X-User-Id`，userId 不来自 query/body）。

**Python 侧改动**：
- `app/tools.py`：
  - 新增 `_parse_java_json_result`（结构化 `Result<T>`；HTTP 非 200 / 非法 JSON / code 非 200·0 / data=null → `upstream_error`；`40006`→`not_found`；Java 400 `BizException`→`business_error` 并透传 message）；
  - 新增 9 个 `@tool`：`list_my_orders`、`get_order_detail`、`preview_order`、`get_my_coupons`、`list_available_coupons`、`get_product_reviews`、`get_cart`、`list_favorites`、`list_addresses`；统一返回 JSON 包 `{"ok":true,"data":...}` / `{"ok":false,"error_code","message"}`；
  - 输入 schema 做与 Java 一致的钳制（订单 page<1→1、size<1→5、>20→20；评价 size 上限 10、rating 1-5；券 status 归一；`preview_order.items` 1-20 条、`order_no` 字符白名单）；`get_product_reviews` 复用 `_resolve_product_id` 焦点补全/多款澄清；`preview_order` 是语义只读的 POST 试算。
- `app/graph1/intent.py`：goal 新增 `order/coupon/preview/cart/favorite/address/after_sale`；`app/graph1/plan.py`：ToolName 新增 9 个工具。
- `app/graph1/node.py`：
  - `TOOL_REGISTRY = dict`（12 工具）、`TOOL_BY_NAME = dict(TOOL_REGISTRY)`、`READ_ONLY_TOOLS` 登记 12 个只读工具，`SIDE_EFFECT_TOOLS` 仍为空（不触发 HITL）；
  - planner payload 补充 `recent_dialogue`（最近 6 条用户/助手正文，截 300 字）与 `focus_products`，供订单号/券 id/指代等参数只能取自用户原话或焦点；`_validate_and_normalize_plan` 按工具 schema 归一化并拒绝焦点外商品 id、非法 status、缺 `order_no` 等；
  - `_service_evidence` 把 JSON 包转结构化 evidence：`orders/order_detail/coupons/coupon_templates/order_preview/review_excerpts/cart/favorites/addresses`；`not_found`/`business_error` → `not_found`/`rejected`（合法负向证据交 responder 转述）；`needs_clarification` → 现有澄清分支；其他失败 → `error` → `tool_error` 兜底；
  - `verify_evidence`：空列表/业务拒绝属于合法证据不触发 `empty_result` 重规划；`fallback_message(code, goal=...)` 对客服目标 `TOOL_ERROR` 用“查询服务暂时不可用，请稍后再试。”；
  - `check_answer`：客服目标或 evidence 为客服类时跳过商品价目守卫（否则订单列表多条“xx元”会被 `ungrounded_price_list` 误杀）；`save_focus.DETAIL_TOOLS` 加 `get_product_reviews`。
- `app/prompts/system.py`：`PARSER_PROMPT_VER=parser_v2`、`PLANNER_PROMPT_VER=planner_v2`、新增 `RESPONDER_PROMPT_VER=responder_v2`；明确 order 默认 `list_my_orders`、只有原话/历史有订单号才 `get_order_detail`、`after_sale` 空计划、不许用“id=数字/商品行格式”写订单/券数据、不编造物流/售后/券适用性。
- 测试：新增 `scripts/test_service_tools.py` 覆盖解析器、9 工具路径/参数/请求体/鉴权头/错误分派、分页钳制、空列表合法、not_found/business_error、上游失败目标感知兜底、after_sale 空计划、焦点外 id 规划拒绝、prompt/schema/注册一致性；全部既有 Python 自检回归绿（`test_graph1_postgres.py` 因本机 Postgres 55432 未启动失败，属环境依赖）。

### 3.9 Java 售后 v1 + 前端售后页面（✅ 2026-12-20；Python 预检/RAG 见 §3.10）
**范围**：用户确认先做“Agent 售后资格预检 + 政策解释 + 引导用户”，Java 负责售后单数据与业务操作（创建/审核/退货物流/模拟退款）；Python 规则预检 + 政策 RAG 已于 §3.10 接入。

**Java 实现（C:\SalesWithAgent\SalesWIthAgent，详见该仓 `docs/Agent-完成步骤清单.md` 第十六节）**：
- `docs/sql/after_sale.sql`：`after_sale_tickets / after_sale_items / after_sale_logs`（幂等建表，已在本机 MySQL 执行）；状态机 `PENDING_REVIEW → APPROVED → RETURNING → COMPLETED / REJECTED / CANCELLED`；
- v1 规则：仅普通订单；待发货/待收货无时限整单仅退款；已完成在 `receive_time + 7×24h` 内支持仅退款/退货退款；规则未命中统一 `40012「不好意思，不允许退货」`；退款模拟为直接 COMPLETED；
- 接口：用户端 `/api/aftersales`（申请/列表/详情/取消/填回寄物流）、管理端 `/api/admin/aftersales`（同意/拒绝/确认收货，沿用 `/api/admin/**` 的 JWT + X-Admin-Token）、Agent 只读 `/internal/aftersales`（`X-Internal-Token + X-User-Id`，供后续 Python 查询售后进度）；`/internal/aftersales` 写入接口按约定暂不开放给 Agent；
- 一致性：提交/审核锁订单行/售后单；进行中售后阻止 `cancelOrders`（40017）；待发货/待收货退款完成复用取消订单领域副作用（库存/销量/优惠券/订单已取消/Outbox）；已完成退货确认收货按售后明细回补库存/销量、不回券；订单明细 VO 增加 `orderItemId`；
- 集成测试 `AfterSaleServiceIntegrationTest` 9/9 通过（真实本地 MySQL，测试事务回滚），`mvnw compile` 通过；启动应用后 `/api/aftersales`、`/api/admin/aftersales` 无凭证 401，前端新 JS 200 可访问，JS `node --check` 通过。
- 前端：订单详情新增「申请售后」与售后记录；新增 `AfterSaleForm.js`（售后类型/商品行数量/原因/自述事实，带幂等键）与 `AfterSalePanel.js`（我的售后：筛选/取消/填写退货物流）；`index.html`/`router.js`/`Me.js`/`api.js`/`pages.css` 已接入。

**下一步（Python 侧）**：§3.11 已完成 P0：售后回答硬校验、Java 只读预检支撑（商品行/数量/金额）与政策 RAG 真实索引/端到端联调；基础规则/RAG/售后进度工具见 §3.10。

### 3.10 售后政策规则引擎 + 政策 RAG + 售后工具（✅ 2026-12-20，2026-12-21 扩展）
**定位**：Python 负责结构化规则判定（advisory 预检）+ RAG 条款检索解释 + 售后进度只读查询；Java 负责售后单创建/审核/退货物流/模拟退款。规则文件与 Java `app.after-sale.policy-version` 对齐为 `2026-12-21.2`。

- **规则文件** `app/policies/after_sale_policy.yaml`：`schema_version/policy_id/policy_version/effective_from/effective_until/timezone/defaults/rules`；共 12 条规则（`2026-12-21.2` 对齐 Java 秒杀售后口径）：
  - `AS-002` 换货暂不支持（priority 1100，ineligible，提示“暂不支持换货”）；
  - `AS-101/102` 待发货/待收货不支持退货退款（priority 1000/990，ineligible，「不好意思，不允许退货」；普通/秒杀订单均适用）；
  - `SK-002` 已完成秒杀订单窗口内不支持退货退款（priority 980，ineligible，提示“秒杀订单仅支持仅退款”）；
  - `SK-001` 已支付秒杀订单未支付拦截（priority 970，`order.paid_at is_null`，ineligible，提示“秒杀订单尚未支付，不能申请售后”）；
  - `AS-003` 订单已有进行中的售后（priority 900，fact `order.after_sale_active == true` → ineligible，文案“该订单已有进行中的售后申请，暂不能重复申请。”，引导「我的-我的售后」；优先级低于状态/类型/支付校验、高于可申请规则）；
  - `AS-201/202` 待发货/待收货整单仅退款（priority 700/690，eligible，无时间限制；普通/已支付秒杀订单均适用）；
  - `AS-203` 已完成 `receive_time + 168h` 内普通订单退货退款（priority 680，eligible，含边界）；
  - `AS-204` 已完成 `receive_time + 168h` 内仅退款（priority 670，eligible；普通订单可按订单行部分申请，秒杀订单仅整单仅退款且退款后资格不恢复）；
  - `AS-302` 已完成但缺签收时间（priority 660，ineligible，与 Java 40012 对齐，普通/秒杀订单均适用）；
  - `AS-301` 已完成超 168h（priority 650，ineligible，普通/秒杀订单均适用）；
  - `defaults`：未命中一律 ineligible +「不好意思，不允许退货」+ 兜底条款/引导。
- **规则引擎** `app/after_sale_rules.py`：
  - Pydantic schema：`Condition`（all/any/not/leaf 四选一，op 支持 eq/ne/in/not_in/lte/lt/gte/gt/is_null/is_not_null）、`Rule`、`DefaultDecision`、`PolicyDocument`（rule id 唯一、时区合法、生效窗口）；非法配置 fail closed 抛 `PolicyConfigError`；
  - `load_policy`/`get_policy`（按文件 mtime 缓存；支持 `AFTER_SALE_POLICY_FILE`）；
  - `build_facts(order_data, after_sale_type, policy, now)`：由 Java 订单详情构建 `order.status/order.order_type/order.receive_time/order.after_sale_active/...`、`hours_since_receive`（服务端时间按政策时区计算）、`request.after_sale_type`；`order.after_sale_active` 读取 Java 订单摘要 `afterSaleActive`（缺省 false）；
  - `evaluate_policy`：三值逻辑 TRUE/FALSE/UNKNOWN（事实缺失不猜）；priority 降序首个 TRUE 生效；无 TRUE 但有 UNKNOWN 返回 `need_info`，内部 `missing_fields` 保存缺失事实路径供审计，`missing_info` 由 `FACT_LABELS`/`describe_missing_facts` 翻译成用户可读中文信息项（如“订单签收时间”“售后类型（仅退款还是退货退款）”），`message` 也只拼中文信息项、不出现后端字段路径；否则走 defaults；未生效/过期抛 `PolicyNotEffectiveError`。
- **政策 RAG** `app/policy_rag.py` + `app/create_policy_milvus.py`：
  - `clause_documents`：每条启用规则 + 默认兜底条款各一个 chunk；`search_text` 由标题/判断口径/条款原文/办理引导渲染（RAG 检索用），索引存 `rule_id/policy_version/title/decision/reason_code/citation/guidance`；
  - `build_policy_rows`：调用 `aembed_documents`，校验条数、1024 维、非 bool/NaN/Inf 后才生成行；
  - `search_policy_clauses`：独立 Milvus 集合 `policies`，`filter=policy_version == "<当前版本>"`，输出 `score` 与条款字段，可配置 `POLICY_RAG_TOP_K`/`POLICY_RAG_MIN_SCORE`；索引缺失/检索异常抛 `PolicyIndexError`（fail closed）；
  - 建库命令 `python -m app.create_policy_milvus`：显式 schema（id/vector/元数据 VARCHAR 字段），写 `policies__staging` → 校验 row_count → `policies→policies__backup` 换名 → `staging→policies` → load；失败清理/回滚、支持中断残留恢复；空数据拒绝重建；
  - `app/embedding.py` 抽取公共 `create_embedding_model()`（text-embedding-v4/1024 维/超时/重试）；`tools.py` 的 `embed_model` 改用它并保留 `EMBED_TIMEOUT_S/EMBED_MAX_RETRIES`；`app/milvus.py` 的 `get_milvus()` 同时 load `products` 与 `policies`。
- **售后工具**（`app/tools.py`，均为只读）：
  - `search_after_sale_policy(query)`：`search_after_sale_policy` 输入 schema 校验 → `get_policy()` → `embed_model.aembed_query` → `asyncio.to_thread(search_policy_clauses, ..., policy.policy_version)` → 返回 `{policy_version, query, clauses}` JSON 包；embedding/索引失败→`upstream_error`，空结果→`business_error`；只解释政策，不判定资格；
  - `precheck_after_sale(order_no, after_sale_type, items?)`：类型归一化（含“仅退款/退货退款/换货”别名）→ 读政策 → 所有类型（含换货 `EXCHANGE`）统一调用 Java 只读 `POST /internal/aftersales/precheck`（Java 规则元数据引擎返回权威 decision，换货由 `AS-002` 返回 ineligible）→ Python 以 Java 结论为准，本地政策仅补充 citation/guidance；可选 `items=[{order_item_id?, product_id?, spec?, quantity}]`（Pydantic `PrecheckAfterSaleItemInput` 校验：至少给 order_item_id/product_id、quantity>0、最多 20 条）；Java 负责商品行/数量/累计已占用/金额权威预检；**订单级 eligible 但 `itemsValid=false` 时最终 decision 覆盖为 ineligible（`reason_code=AFTER_SALE_ITEM_INVALID`、`matched_rule_id=null`、保留 `order_policy_rule_id`）**；返回 `policy_version/decision/reason_code/message/citation/guidance/matched_rule_id/matched_rule_title/missing_info/facts_used` 及 `items/items_provided/items_valid/item_error_code/item_error_message/full_order_required/full_order_auto_selected/apply_amount/max_refund_amount`；不传 items 时待发货/待收货/秒杀订单由 Java 自动整单试算，已完成普通订单返回剩余可退数量与最大可退金额；不创建售后单；
  - `list_my_after_sales(status, order_no?, page, size)`（2026-12-21 新增）：调用 Java `GET /internal/aftersales`，status 支持 all/PENDING_REVIEW/APPROVED/RETURNING/COMPLETED/REJECTED/CANCELLED 及中文别名（待审核/已同意/退货中/已完成/已退款/已退货退款/已拒绝/已取消），order_no 可选（SG 开头），page≥1，size 默认 5/最大 20；返回 Java PageResult 原样 JSON；空 items 合法；
  - `get_after_sale_detail(ticket_no)`（2026-12-21 新增）：调用 Java `GET /internal/aftersales/{ticketNo}`（ticket_no 必须来自消息/对话，AS 开头），返回售后单详情；`_parse_java_json_result` 新增 `AFTER_SALE_NOT_FOUND_CODE=40013` → `not_found`（文案“售后单不存在或无权查看”）；
- **graph1 接入**：
  - `plan.py` ToolName、`node.py` TOOL_REGISTRY/TOOL_BY_NAME/READ_ONLY_TOOLS/SERVICE_TOOL_NAMES 共增 4 工具（搜索政策/预检/售后列表/售后详情）；规划校验增 4 分支（precheck 要求 order_no 合法 + after_sale_type 合法；policy 查询 query 非空；list 参数归一/status 合法；detail ticket_no 格式合法）；
  - `_service_evidence` 增 `after_sale_policy` / `after_sale_precheck` / `after_sales` / `after_sale_detail` kinds，并加入 `_SERVICE_EVIDENCE_KINDS`/`_POSITIVE_EVIDENCE_KINDS`；`after_sale` 从 `NO_TOOL_GOALS` 移除并加入 `_TOOL_REQUIRED_GOALS`（必须至少一个工具步骤，禁止空计划静默“暂不支持”）；
  - prompt 升 **parser_v4 / planner_v5 / responder_v7**：after_sale 通用政策→`search_after_sale_policy`、订单号+类型明确→`precheck_after_sale`（明确商品/数量且能从消息/对话/focus_products 确定时传 items；不编造 order_item_id/product_id；不指定商品时省略，整单类订单自动整单试算）、售后进度（有 AS 开头售后单号→`get_after_sale_detail`；无售后单号→`list_my_after_sales`）、想售后但无订单号→`list_my_orders`（禁止编造订单号/单号，不能同轮把 list 结果传给下一工具）；responder 按 `after_sale_precheck` 的 decision 解释（eligible/ineligible/need_info/manual_review）、引用 message/citation/guidance/matched_rule_id 并必须带“预检结果仅供参考，最终以实际提交售后时的系统审核为准”；商品行/数量/金额仅用 evidence 的 items/apply_amount/max_refund_amount 转述（金额为试算、最终以实际提交审核为准；整单要求/items_valid=false 如实说明，不输出字段名）；按 `after_sale_policy` clauses 解释通用政策；按 `after_sales`/`after_sale_detail` 如实转述售后状态/类型/金额/审核备注/退货物流（枚举翻译成待审核/已同意/退货中/已完成/已退款/已退货退款/已拒绝/已取消），禁止代提交/取消/填物流/承诺到账；移除旧“不支持在线售后”口径，改为引导「我的-订单→订单详情→申请售后」/「我的-我的售后」。
  - 订单售后摘要接入（2026-12-21）：Java `/internal/orders*` 增加 `afterSaleStatus/afterSaleStatusText/afterSaleType/afterSaleTicketNo/afterSaleActive`；`list_my_orders`/`get_order_detail` 证据原样带出，responder_v6 要求订单类回答如实转述售后状态（售后待审核/退货待寄回/退货中/已退款/已退货退款），`afterSaleActive=true` 时说明暂不能取消/确认收货并引导「我的-我的售后」，不得输出字段名。
  - 用户补充信息文案：responder 的 `need_info` 只使用 `missing_info` 中的中文信息项（如“订单签收时间”），明确禁止输出 `missing_fields`/`missing_info`/`order_no`/`order.status`/`order.receive_time`/`request.after_sale_type`/`product_id`/`reference`/`clarification` 等后端字段名/代码名；parser 的 `clarification.question`/`missing` 也只写面向用户的中文问题与信息项。通用 `build_clarify_text` 新增 `CLARIFY_SLOT_LABELS` + `describe_missing_slots` 把槽位名翻译成中文（如 `reference`→“想了解的是哪一款商品”、`order_no`→“订单号”），歧义候选改为“序号. 商品名称”不再展示 `id=` 内部字段。
- **政策回归评测（Policy Regression，2026-12-21 新增）**：
  - `app/policies/eval/after_sale_policy_cases.yaml`：28 个金标 case，覆盖待发货/待收货各类型、已完成 167h/168h/168.1h 边界、不带时区签收时间按政策时区解释、缺签收时间、换货、待支付/已取消默认兜底、AS-003 已有进行中售后、缺 order.status→need_info、旧版 2026-12-20.1 版本切换、当前/旧版未生效、夹具过期窗口，以及秒杀订单待发货仅退款 eligible、秒杀退货退款不支持（待发货固定文案 / 已完成窗口内 SK-002）、秒杀已完成仅退款 eligible、秒杀未支付 SK-001、秒杀超时 40012；每条 case 固定 `now`，不随当天漂移；
  - `app/policies/archive/after_sale_policy_2026-12-20.1.yaml`：历史政策快照（10 条规则、无 AS-003），**仅**用于版本回放，不参与运行时加载；
  - `app/policies/eval/fixtures/after_sale_policy_window_expired_fixture.yaml`：过期窗口夹具（避免修改真实政策有效期）；
  - `app/after_sale_policy_eval.py`：金标 schema（Pydantic，case id 唯一、expected/expected_error 二选一）、加载、`policy_file` 仅允许位于 `app/policies` 下的越界保护、按文件路径缓存政策（同一版本只加载/校验一次）、逐 case 调用 `build_facts/evaluate_policy` 回放、期望字段比较（decision/reason_code/matched_rule_id/policy_version/message/message_contains/missing_info/expected_error）、分类汇总；
  - `scripts/eval_after_sale_policy.py`：CLI 回放；支持 `--cases`、`--verbose`、`--json-report`（写出 JSON 报告）；退出码 0=全过 / 1=有失败 case / 2=配置错误，可接 CI；
  - 与 Java 的分工：**多次部分售后、累计数量**由 Java 权威校验，Java `AfterSaleServiceIntegrationTest.completedOrderMultiplePartialReturnRefundsRespectCumulativeQuantity` 覆盖（同一订单 2 件先退 1 件完成、再退 1 件完成，第三笔申请累计数量超限被 40016 拒绝）；本回归集只覆盖 Python 侧订单级政策规则，不模拟 Java 表/状态机。
- **测试**：新增 `scripts/test_after_sale_policy.py`，覆盖规则 schema 校验/生效窗口/三值逻辑/缺事实 need_info/默认兜底、v1 决策矩阵与 168h 边界（含 AS-003 已有进行中售后场景）、条款文档与建库行校验、检索过滤/min_score/失败语义、**真实 Milvus Lite 临时库**建库→版本过滤检索→二次重建换名→空数据拒绝、4 个售后工具成功/错误/参数校验（含 `list_my_after_sales` / `get_after_sale_detail`、40013→not_found、precheck 的 Java 预检支撑商品行/数量/金额与覆盖语义）、政策索引健康检查（当前版本 available / 旧版本不可用）、graph1 预检/政策咨询/售后进度列表/详情证据/规划拒绝/注册与 prompt 一致性、**政策回归金标集 28/28 全绿 + 篡改期望必须 FAIL + policy_file 越界拒绝**、**售后回答硬校验（决策矛盾/字段泄露/未知规则与单号/免责声明/need_info/状态矛盾/未发生承诺/fallback）**，以及“用户补充信息不暴露后端字段名”（`missing_info` 中文项、预检结果不含 `missing_fields`、通用澄清槽位翻译、歧义候选无 `id=`、parser/responder prompt 禁字段名），全部通过；全部既有 Python 自检回归通过（2026-12-21 本地 `pg_checkpoint` 集群与 Redis 启动后，`test_graph1_postgres.py` 真实 Postgres checkpointer/runtime 生命周期测试亦通过）。
- **未做/注意（2026-12-22 更新）**：
  - 真实政策索引已重建到 `data/milvus.db` 的 `policies` 集合（policy_version `2026-12-21.2`，13 条 chunk：12 条规则 + DEFAULT），启动日志 `policy index ready version=2026-12-21.2 rows=13`、`GET /health/policy-index` 返回 `ok=true`；DASHSCOPE_API_KEY 来自当前 Windows 用户级环境变量（不写入 `.env`），重建命令为 `python -m app.create_policy_milvus`，重建前需释放 Milvus Lite 文件锁（停止 Python 服务/热重载进程）；建库前 `search_after_sale_policy` fail closed 返回不可用、不编造政策；
  - precheck 订单级规则由 Python 规则引擎判定（状态/时间/类型/秒杀/缺签收时间/已有进行中售后），商品行/数量/累计已占用/金额由 Java 只读 `/internal/aftersales/precheck` 权威校验；预检与真实提交均使用 Java 同一评估逻辑，但预检仍是 advisory，不替代提交时的加锁/幂等/并发校验；
  - 真实端到端已联调（2026-12-22）：Java `8080` + Python `8000` + 真实 Milvus 政策索引 + 真实 DASHSCOPE embedding/LLM；政策问答返回 `2026-12-21.2` 条款；真实订单 `SG20261214191658787145`（用户 8，待发货普通单）预检返回 AS-201、整单仅退款、可退金额 4088.00 元，回答使用 `responder_v7` 格式并经售后回答硬校验；同一订单传 `items=[{product_id:2, quantity:1}]` 时 Java 预检返回 `itemsValid=false`/40016「未发货/待收货订单仅支持整单申请仅退款」，Python 最终 decision=ineligible、reason_code=AFTER_SALE_ITEM_INVALID；
  - 本地服务启动需先确认 checkpoint Postgres（`data/pg_checkpoint`，127.0.0.1:55432，库 `agent_checkpoints`）与 Redis 在运行；2026-12-21 启动故障排查结论保留：`psycopg_pool.PoolTimeout` 根因是本地 `pg_checkpoint` 集群未运行，启动集群后 `scripts/test_graph1_postgres.py` 与 FastAPI lifespan 启动检查均通过。

### 3.11 P0 落地：售后回答硬校验 + 商品行/数量/金额预检 + 政策 RAG 真实索引与 E2E（✅ 2026-12-22）

**范围确认**：用户选择“做 1、2、3，不做 4”（不做 RAG/planner 路由评测集），预检粒度选择“Java 提供只读预检支撑接口”。

- **P0-① 售后回答硬校验**：新增 `app/graph1/after_sale_answer_guard.py`（确定性、基于已验证 evidence、不调 LLM），在 `node.check_answer` 中即使 `service_mode` 跳过商品编造守卫也始终执行：
  - 禁止输出后端字段/代码名（`order_no/order.status/order.receive_time/order.after_sale_active/items_valid/apply_amount/...` 等）；
  - 禁止未发生动作/承诺（已为您提交/登记/取消/申请/转人工、已同意退款、已退款到账、预计到账、保证退款/一定能退等）；
  - 预检结论一致性：eligible 不得说“不符合条件”，ineligible/need_info/manual_review 不得说“符合条件/已审核通过/已退款/可以申请”等；`need_info` 必须使用 `missing_info` 中文项（或明确要求补充）；预检回答必须带“仅供参考”且落到“实际提交/系统审核/最终以”；
  - 回答中规则编号（`AS-xxx`/`SK-xxx`）必须来自 evidence（matched_rule_id/order_policy_rule_id/clauses）；售后列表/详情回答中出现的售后单号必须来自 evidence；PENDING_REVIEW/APPROVED/RETURNING 不得声称已退款/已退货退款/已同意等未发生状态；
  - 新增 `FailureCode.AFTER_SALE_ANSWER_INVALID` 与兜底文案（“售后信息核验异常，请稍后再试或联系平台人工客服。”），`VIOLATION_TO_FAILURE_CODE` 映射 `after_sale_answer_invalid`；`scripts/test_failure_code.py` 枚举与映射断言同步更新；
  - 测试覆盖 8 类校验与图链路 fallback（错误回答最终 `final_status=FAILED`、`failure_code=after_sale_answer_invalid`，不把错误回答发给用户）。
- **P0-② Java 只读预检支撑 + 预检支持商品行/数量/金额**：
  - Java 新增 `AfterSalePrecheckDTO/AfterSalePrecheckItemDTO/AfterSalePrecheckVO/AfterSalePrecheckItemVO`、`AfterSaleService.precheck`、`POST /internal/aftersales/precheck`（`X-Internal-Token + X-User-Id`，`@Transactional(readOnly=true)`，不锁单/不写库）；返回订单事实（status/orderType/receiveTime/paidAt/afterSaleActive）、整单要求、`items`（purchased/used/available/requested/refundAmount）、`itemsValid/itemErrorCode/itemErrorMessage/applyAmount/maxRefundAmount`；
  - Java `AfterSaleServiceImpl` 把原 `apply` 的商品行校验与金额试算抽取为 `evaluateItems/calculateItems`，`apply` 与 `precheck` 共用同一逻辑（整单/数量/累计占用/分摊折扣/四舍五入一致），避免两处口径漂移；预检支持 `orderItemId` 或 `productId(+spec)` 在订单行内解析；不传 items 时：待发货/待收货/秒杀订单自动整单试算，已完成普通订单返回剩余可退数量与最大可退金额；
  - Python `tools.precheck_after_sale` 扩展可选 `items` 参数与 `PrecheckAfterSaleItemInput`（order_item_id/product_id/spec/quantity 校验），调用 Java 预检支撑；订单级 eligible 但 `itemsValid=false` 时最终 decision 覆盖为 ineligible（`AFTER_SALE_ITEM_INVALID`，`matched_rule_id=null`、`order_policy_rule_id` 保留）；`node._service_evidence` 透传 `items/items_provided/items_valid/item_error_*/full_order_required/apply_amount/max_refund_amount`；planner_v5/responder_v7 增加商品行/数量/金额口径与免责声明要求；
  - Java 测试新增 4 个：待发货自动整单试算、待发货部分商品被 40016 拒绝、已完成普通订单部分/累计占用（完成 1 件后退 1 件可退 50、再退 2 件超过可申请数量、最大可退金额 50）、越权查询 40006；`AfterSaleServiceIntegrationTest` 17/17 通过；
  - Python 测试：`precheck_after_sale` 工具覆盖 POST 调用、items 透传、订单级 eligible+itemsValid=false 覆盖、EXCHANGE 走 Java precheck、错误语义与参数校验；图链路与回归集通过。
- **P0-③ 政策 RAG 真实索引与 E2E**：
  - `policy_rag.policy_index_status()`：检查 `policies` 集合存在/已加载/是否含当前 policy_version，不抛异常；`app/main.py` lifespan 启动时输出 `policy index ready/unavailable` 日志；新增 `GET /health/policy-index` 返回 `{ok, available, policy_version, rows, reason}`；
  - 真实建库：使用当前用户级 `DASHSCOPE_API_KEY` 运行 `python -m app.create_policy_milvus`（先释放 Milvus Lite 锁），`data/milvus.db` 的 `policies` 集合写入 13 条 chunk（12 规则 + DEFAULT），版本 `2026-12-21.2`；真实 embedding 检索验证“签收多久内可以退”Top1 命中 AS-203（score≈0.7787），健康检查返回 `ok=true/rows=13`；
  - 真实 E2E：重启 Python 服务加载新代码与真实索引（`python -m app.main`，脱离原 PyCharm debugger 进程以释放 Milvus 锁后重新启动；Java 8080、Redis、Postgres 55432 正常），`/agent/chat/stream` 政策问答返回并引用 `2026-12-21.2`；真实订单 `SG20261214191658787145`（用户 8，待发货普通单，无进行中售后）预检返回 eligible/AS-201、整单仅退款、可退金额 4088.00 元（回答含免责声明并经硬校验）；直接调用 Python `precheck_after_sale` 传 `items=[{product_id:2, quantity:1}]` 真实打到 Java `/internal/aftersales/precheck`，返回 `itemsValid=false`/40016「未发货/待收货订单仅支持整单申请仅退款」，Python 返回 decision=ineligible、reason=AFTER_SALE_ITEM_INVALID；政策索引未建/版本不匹配时健康检查明确 `available=false`（原服务在旧索引下即返回不可用，证明 fail-closed 生效）；
  - 说明：运行中的 Uvicorn 使用 `--reload` 风格启动（`app/main.py`），修改代码/索引后需确认服务释放/重建锁；重建政策索引与重启 Python 服务已在本次完成，未重启 Java/Redis/Postgres；后续如需恢复 PyCharm 调试启动，重新配置运行即可（用户级 `DASHSCOPE_API_KEY` 仍在）。
- **验证汇总（2026-12-22）**：
  - Python：`scripts/test_after_sale_policy.py`（28/28 回归、回答硬校验、Java 预检支撑、健康检查等）通过；全部 `scripts/test_*.py`（13 个常规自检 + 真实 Postgres）通过；
  - Java：`AfterSaleServiceIntegrationTest` 17/17；`mvnw test` 全量通过（36/36：`AdminAuthIntegrationTest` 3、售后 17、`PythonAgentStreamTest` 4、`AuthInterceptorTest` 4、上下文 1、`SeckillAdmissionExistingOrderTest` 2、`SeckillCompletionIntegrationTest` 5）；
  - E2E：`GET /health/policy-index` = `{"ok":true,"available":true,"policy_version":"2026-12-21.2","rows":13}`；政策问答、真实订单预检（整单/商品行）已真实联调；真实浏览器前端 SSE 对话未做（本轮通过 Python SSE 端点联调）。

### 3.12 可观测性 + 政策版本治理（✅ 2026-12-22）

**范围**：按用户提出的两组缺口实现——①预检/RAG/工具/分路指标、traceId 跨服务关联、告警；②版本同步 CI、政策回归接入 CI、规则冲突/遮蔽分析、发布/归档/灰度流程。未改业务判定语义（仅新增观测与治理门禁）。

#### A. 可观测性

- **跨服务 traceId**（`app/trace_context.py` + `app/logging.py` + Java 最小改动）：
  - 入站中间件 `TraceIdMiddleware`（纯 ASGI，覆盖 SSE 流式响应）读取 `X-Request-Id`（与 Java `TraceContext.HEADER` 一致），校验 `[A-Za-z0-9._-]{1,64}`，缺失/非法生成 32 位 uuid hex；写入 ContextVar、回写响应头；`ContextVar` 贯穿 parser/planner/executor/responder/工具（`asyncio.to_thread` 会复制上下文）；日志格式变为 `... [traceId:...] ...`。
  - Python 调 Java：`_internal_headers` 统一附加 `X-Request-Id`，所有 `/internal/**` 调用（订单/售后/优惠券/购物车/收藏/地址/商品回表与详情/评价）都带同一个 traceId；Java `TraceIdFilter` 读取后在 MDC 记日志并回写响应头；Python 检测回写不一致告警日志。
  - Java→Python：`PythonAgentStream`（SSE 主链路）和 `PythonAgentReply`（旧 `/agent/chat` 接缝）转发当前 MDC traceId 到 `X-Request-Id`；Java 新增 `PythonAgentStreamTest` 断言（测试 4/4 通过）。该改动只涉及两个 Agent 转发类，不涉及 Controller/Service 业务逻辑。
  - 实测 Python 服务 `GET /health/policy-index`/`/health/alerts`/`/metrics` 带 `X-Request-Id: obs-live-trace-001` 时响应头原样回写；日志同一 traceId（如 `[traceId:obs-live-trace-...]`）。
- **Prometheus 指标**（`app/metrics.py` + `app/observability.py` 门面，`GET /metrics` 由 `app/routes/observability.py` 暴露；`requirements.txt` 新增 `prometheus-client`）：
  - 预检：`agent_after_sale_precheck_total{decision,reason_code,matched_rule_id,policy_version}`、`agent_after_sale_precheck_missing_fact_total{fact,policy_version}`、`agent_after_sale_precheck_duration_seconds`；在 `tools.precheck_after_sale` 所有成功/错误路径打点，标签来自最终 merged result（含 Java 商品行校验覆盖后的 decision/reason_code）。
  - RAG：`agent_policy_rag_requests_total{outcome,policy_version}`（ok/empty/error）、`agent_policy_rag_rule_hits_total{rule_id,policy_version}`、`agent_policy_rag_top_score`、`agent_policy_rag_clauses_returned`、`agent_policy_rag_duration_seconds{phase=embedding|milvus|total}`；结构化日志 `rag_metrics query=... top_score=... rules=[...] embedding_ms=... milvus_ms=... total_ms=...`（query 截断 200 字符，不进指标标签避免高基数/PII）。
  - 工具/Java：`agent_tool_calls_total{tool,outcome}`、`agent_tool_duration_seconds{tool}`；`agent_java_requests_total{tool,method,path,status,error_code,outcome}`、`agent_java_request_duration_seconds{tool,path}`；`path` 归一化为模板（`/internal/orders/{orderNo}`、`/internal/aftersales/{ticketNo}` 等）避免订单号/售后单号高基数；`error_code` 区分 40006/40013/业务码/timeout/transport；`_internal_json_request` 与商品回表/详情/评价直调均打点。
  - 导购/售后分路：`agent_planner_plans_total{goal,tools}`、`agent_planner_tool_selected_total{goal,tool}`、`agent_planner_invalid_total{goal,reason}`（reason 归因：too_many_steps/empty_plan/unknown_tool/invalid_args/focus_or_product_id/dependency/validation_error/llm_or_schema_error）、`agent_planner_routing_mismatch_total{goal,tool,family}`（after_sale 选产品工具、购物目标选售后工具、service 目标选产品/售后工具等“选错工具”信号）、`agent_turns_total{goal,status,legacy}`、`agent_fallbacks_total{goal,failure_code,stage}`、`agent_route_retries_total{route,reason}`；graph1 planner/executor/fallback/finalize 与 stream/chat 路由均已接入。
  - 政策索引：`agent_policy_index_available{policy_version}`（1/0）、`agent_policy_index_check_duration_seconds`；启动、`/health/policy-index`、后台扫描共享 `refresh_policy_index_and_alerts()`。
- **告警**（`app/alerts.py` + `ops/observability/prometheus/agent_alerts.yml`）：
  - 进程内滚动窗口（线程安全、有界、默认 5 分钟窗口 + 5 分钟基线）：政策索引不可用（critical，独立于样本窗口）、RAG 空命中率（high，空命中/(ok+empty) ≥ 0.3 且 ≥20 样本）、工具错误率（high，≥0.2 且较基线上升 ≥0.1，基线样本不足时按阈值）、fallback 率（high，fallback/turn ≥0.1 且 ≥10 轮）、planner_invalid 率（medium ≥0.1）、分析跳过/不可达等由治理门禁兜底；日志只在状态切换输出 `ALERT ACTIVE`/`ALERT RESOLVED`（首次 active 也会输出）。
  - 阈值可通过 `OBS_ALERT_WINDOW_S`/`OBS_ALERT_BASELINE_S`/`OBS_ALERT_SCAN_S`/`OBS_ALERT_MIN_SAMPLES_*`/`OBS_ALERT_*_THRESHOLD`/`OBS_ALERT_SPIKE_DELTA` 调整；`app.main` lifespan 启动时即检查一次，并起后台 `alert_monitor_loop`；`GET /health/alerts` 返回 `{ok, checked_at, policy_index, thresholds, alerts, active_alerts}`。
  - Prometheus 规则覆盖：`AgentPolicyIndexUnavailable`、`AgentPolicyRagEmptyRateHigh`、`AgentToolErrorRateSpike`、`AgentFallbackRateSpike`、`AgentPlannerInvalidRateSpike`、`AgentJavaInternalRequestErrorSpike`（JVM 侧由 Prometheus/Alertmanager 抓 `/metrics` 接管）；抓取与告警说明见 `ops/observability/README.md`。
- **实测**：Python 服务（`127.0.0.1:8000`，Redis 6379/Postgres 55432 已启动）`/metrics` 200（约 6.7KB，含 `agent_policy_index_available{policy_version="2026-12-21.2"} 1.0`）、`/health/alerts` 200（active_alerts 为空）、`/health/policy-index` 200；Java 8080 在本轮后段未监听（外部进程状态），跨服务 trace 头由 Java 单测覆盖 `PythonAgentStreamTest`。

#### B. 政策版本治理

- **版本同步**（`app/policy_governance.py` + `scripts/check_policy_version_sync.py`）：解析 Python YAML `policy_version`、Java `application.yaml` 的 `app.after-sale.policy-version`（支持 `${ENV:default}` 取默认值，占位符无默认值判定失败）以及 `AfterSaleServiceImpl` 的 `@Value` 默认值；三处一致返回 0/JSON，不一致退出 1 并列出差异。当前三处均为 `2026-12-21.2`。
- **规则冲突/遮蔽分析**（`app/policy_analysis.py` + `scripts/analyze_policy_conflicts.py`）：基于代表域枚举 + 正式三值 `eval_condition`，对高/低优先级规则对计算：
  - `shadowed`（低优先级全部可满足赋值被高优先级 TRUE 覆盖，硬失败）、`unreachable`（条件永假，硬失败）、`same_priority_overlap`（同优先级重叠、依赖文件顺序，硬失败）、`analysis_skipped`（枚举空间过大，硬失败）；
  - `overlap`（部分重叠，warning；可 `--fail-on-overlap` 严格失败）；加入 `order.receive_time` 与 `hours_since_receive` 的确定性一致性约束以消除 AS-302 与时效规则的伪重叠。
  - 当前基线：12 条启用规则，`shadowed=0 unreachable=0 same_priority_overlap=0 analysis_skipped=0 overlap=19`（全部为预期内优先级设计：EXCHANGE/进行中售后/秒杀未支付/类型规则对可申请规则的部分抢先命中），示例与比例输出可供评审。
- **CI 门禁**（`scripts/ci_policy_gate.py` + 两仓 `.github/workflows/policy-governance.yml`）：
  - gate 顺序：版本同步 → 冲突分析 → 以子进程调用 `scripts/eval_after_sale_policy.py --json-report ...`（确保与本地命令完全一致）→ 汇总 PASS/FAIL 与 JSON 报告；`eval_after_sale_policy.py` 新增 `--policy`（相对 `app/policies`）用于候选/draft 政策回放。
  - 两个 CI workflow 触发：push/PR 路径过滤 + daily schedule + manual dispatch；workflow 校验必需仓库变量（Python 仓 `JAVA_REPO_REPOSITORY`，Java 仓 `AGENT_SERVICE_REPOSITORY`；分别可选 `_REF`、私有仓 `_TOKEN`），checkout 两仓、安装依赖、运行 gate 并上传报告 artifact。本地可直接运行同一 gate 命令（见 `ops/policy/README.md`）。
- **发布/归档/灰度**（`scripts/policy_release.py` + `ops/policy/README.md`）：
  - 流程：版本/冲突/回归门禁 → 归档当前政策快照到 `app/policies/archive/after_sale_policy_<version>.yaml`（同版本同内容幂等、同版本不同内容拒绝覆盖）→ 可选 `--build-index` 重建索引 → 输出灰度/观察/回滚步骤；
  - 已执行一次发布脚本（不带 `--build-index`）：版本/冲突/回归通过并归档 `after_sale_policy_2026-12-21.2.yaml`；加上既有 `2026-12-20.1` 共两份历史归档；
  - 灰度边界：采用实例级 `AFTER_SALE_POLICY_FILE` 选择候选文件 + 对应索引版本 + 指标/告警观察；未实现按用户/会话的流量染色（属于需要产品拍板的后续项，未擅自引入）。
- **测试**：新增 `scripts/test_observability.py`、`scripts/test_policy_governance.py`；前者覆盖 trace 中间件/日志/出站头、指标族与标签、真实 `_internal_json_request` 40013→not_found 与 timeout 指标、滚动窗口阈值/突增/状态告警、环境变量阈值、Prometheus 规则 YAML；后者覆盖版本一致/不一致/占位符、Synthetic SHADOWED/UNREACHABLE/同优先级重叠、CI gate 子进程调用回归 CLI、归档幂等/内容冲突拒绝、发布 dry-run 指引、workflow YAML。
- **验证（2026-12-22）**：全部 16 个 `scripts/test_*.py`（含 `test_observability.py`、`test_policy_governance.py`、真实 Postgres `test_graph1_postgres.py`）通过；Java 全量测试 **49/49**（`AfterSaleServiceIntegrationTest` 17、`PythonAgentStreamTest` 4 等，含并存新增的后台/权限/通知测试）通过；`/metrics`、`/health/alerts`、`/health/policy-index` 实测 200；`ci_policy_gate.py --java-root` 实测 PASS，政策索引已就绪。
- **说明/注意**：
  - 告警阈值/窗口是初始运营值，生产需按真实 QPS 与历史基线调优；Prometheus 规则与进程内阈值需同步维护；
  - 本机 Redis 容器在会话间隙退出后已重新启动（`docker start redis`）；Python 服务已重新启动为 `python -m app.main`（用户级 `DASHSCOPE_API_KEY`），日志在 `data/python_service_stdout.log`/`python_service_stderr.log`；若再遇启动失败先确认 Redis 6379、Postgres 55432 在运行；
  - traceId 关联已实现“Python 出站 → Java”以及“Java 两个 Agent 转发类 → Python”，但 Java 侧其它非 Agent 调用 Python 的入口（若未来新增）需要同样带 `X-Request-Id`；当前仅 `PythonAgentStream`/`PythonAgentReply`。

### 3.13 Agent 写操作 UI 交接（人工最终确认，2026-12-22）

> 当前实现已二次演进为 §3.14 的 **UI 卡片注册表 + 全部 UI 写入口登记**；本节保留 9 类初版交接的设计与当时验证记录，prompt 版本/测试数量等以 §3.14 为准。

**目标**：用户要求下单（**仅结算当前购物车**）、取消订单、支付、确认收货、评价、提交售后、取消售后、填写退货物流、修改地址时，Agent 先只读校验/追问，回复操作入口卡片；用户点击后打开现有业务界面并预选参数，**最终确认按钮必须由用户在业务界面点击**。Python 不新增任何写工具，也不调用下单/取消/支付/售后/物流/地址写接口。

#### 协议与确定性门禁

- `app/graph1/ui_actions.py`：
  - `UiActionProposal`（planner 输出 schema）支持 9 类 action：`cart_checkout / order_cancel / order_pay / order_receive / order_review / after_sale_apply / after_sale_cancel / after_sale_return / address_edit`；校验订单号/售后单号格式、正整数 id、售后类型（仅 `REFUND_ONLY/RETURN_REFUND`）、售后商品行（复用 `PrecheckAfterSaleItemInput`）；归一为前端 camelCase `{"action","params","requires_user_confirm":true}`。
  - `gate_ui_action(action, evidence)`：**必须被只读 evidence 证明当前允许才下发**；否则丢弃 action，由响应基于 evidence 解释原因/让用户补充信息。门禁规则：购物车非空且至少一件已勾选；取消订单仅待支付或待发货普通单且无进行中售后；支付仅待支付；确认收货仅待收货且无进行中售后；评价仅已完成且有未评价订单项（可按 product_id/spec 过滤）；售后申请仅预检 `decision=eligible` 且订单/类型/商品行匹配；取消售后仅 `PENDING_REVIEW/APPROVED`；退货物流仅 `RETURN_REFUND` 且 `APPROVED`；地址编辑要求地址簿 evidence 且指定 id 必须存在（不传 id 时打开地址管理列表）。
- `app/graph1/plan.py`：`Plan.ui_action: UiActionProposal | None`；`app/graph1/state.py` 新增 `ui_action`；planner 节点在结构化输出后归一 action（非法 action → `planner_invalid`）；`verify_evidence` 阶段执行门禁并写回；`fallback/clarify/finalize` 保证失败/澄清轮次不下发 action。
- `app/graph1/ui_action_answer_guard.py`：接入 `check_answer`，新增 `FailureCode.UI_ACTION_ANSWER_INVALID`。带 action 时禁止“已为您取消/已支付/已下单/已提交/已确认收货/已评价/已修改地址/已填写物流/已为您打开”等完成或已打开声称，禁止泄漏内部 action/params 字段，必须包含点击/打开入口和用户确认引导；无 action 时禁止声称“请点击下方操作卡片/已为您准备入口”。
- Prompt：`PLANNER_PROMPT_VER=planner_v6` 新增写操作专项规则（只读 steps + ui_action；未明确标识/类型时不输出 action 并追问）；`RESPONDER_PROMPT_VER=responder_v8` 新增 action 卡片话术、禁止已完成/已打开声称、无 action 时按 evidence 解释。
- SSE：`app/routes/stream.py` 仅在成功轮次 `done` 帧附带 `ui_action`；失败/编造兜底轮次绝不携带。

#### 前端（静态 JS，不改 Java 业务写接口）

- `SupportView.js`：消息气泡下渲染 Agent 操作卡片（标题/说明/“打开…”按钮），点击只做导航/打开现有界面，不调用任何写 API；`api.js` `mapSupportMessage` 映射后端 `extra.ui_action`，历史消息刷新后仍显示卡片；`done`/`persisted` 事件都能挂载 action。
- 界面落点：
  - 下单（仅当前购物车）→ `Cart.load()` 后取已勾选商品打开现有 `Checkout` 结算弹窗，用户选地址/券并点击提交订单；
  - 取消订单/支付/确认收货/评价 → `OrderDetail`；新增详情页“确认收货”按钮与已完成订单项“评价”入口；
  - 提交售后 → `OrderDetail` 自动打开现有 `AfterSaleForm`，按 action 预选售后类型/商品行/数量（用户可修改，最终点击提交）；
  - 取消售后/退货物流 → `#/me/aftersales`（`AfterSalePanel`）：定位/高亮售后单；退货物流自动打开填写弹窗，由用户填写并提交；
  - 修改地址 → `#/me/address`（`AddressPanel`）：有 `address_id` 时打开编辑表单，无 id 时打开地址管理列表由用户选择编辑/新增；
  - 一次性预置经 `Store.uiPreset` 传递，目标页面消费后清空；不落业务数据。
- 新增/修改文件：`js/components/SupportView.js`、`api.js`、`store.js`、`OrderDetail.js`、`AfterSaleForm.js`、`AfterSalePanel.js`、`AddressPanel.js`、`css/pages.css`。全部 `node --check` 通过。

#### Java（持久化操作卡片，复用已有 `extra` JSON 列，不需要 DDL）

- `Agent/PythonAgentStream.java`：从 Python `done` 帧提取 `ui_action`，以 `extra={"ui_action":...}` 持久化助手消息；转发原 `done` 帧给前端；无 action/解析失败不阻断正常回复。
- `VO/MessageVO.java` 新增 `extra: JsonNode`；`Repository/SupportRepository.java` 查询/映射/插入 `agent_messages.extra`（`insertReply(conversationId, content, role, extraJson)` 重载，旧三参兼容）；`agent_messages.extra` 为已有 JSON 扩展列，无需迁移。
- 测试：`PythonAgentStreamTest` 5/5（新增 ui_action 提取与落库断言）；`SupportRepositoryExtraIntegrationTest` 2/2（真实 MySQL 事务回滚验证 extra JSON 写入/读回与旧三参兼容）。

#### 验证（2026-12-22）

- 新增 `scripts/test_ui_actions.py`：schema/归一、9 类 action 门禁、回答硬校验、graph1 取消订单与售后申请链路（含证据不允许时丢弃 action、声称已完成时 fallback）、SSE done action 携带/失败不携带。
- 全部 **17 个** Python `scripts/test_*.py`（含 `test_graph1_postgres.py`）通过；Java 全量测试 **55/55** 通过。
- 实测 Python 服务（`127.0.0.1:8000`，真实 LLM + Java 8080）SSE：
  - “帮我取消订单 SG20261214191658787145” → `ui_action=order_cancel`，提示点击操作卡片后由用户点击取消订单；
  - “帮我结算购物车”（用户 4，4 件已勾选）→ `ui_action=cart_checkout`；
  - “帮我取消售后 AS20261221002109377752” → `ui_action=after_sale_cancel`；
  - “帮我修改收货地址” → `ui_action=address_edit`；
  - “帮我给订单 SG20261214191658787145 申请仅退款售后” → `ui_action=after_sale_apply`（预检 eligible）。
  - 支付/确认收货/评价等受当前数据库无对应状态订单影响未逐一做真实 LLM 冒烟，门禁与图链路由 `test_ui_actions.py` 覆盖。
- **注意**：当前 8080 上运行的 Java 进程是本次改动前启动的旧字节码，需重启 Java 服务后新的 `extra` 持久化与静态前端资源才会生效；本次 Java 侧通过单测与真实 MySQL 集成测试验证。

### 3.14 UI 卡片注册表（Python 唯一事实来源）+ 全量 UI 写入口登记（✅ 2026-12-22）

**目标**：用户提出“把能调哪些卡片注册在一处，agent 根据用户问题决定是否调卡片；领取优惠券等全部 UI 写入口一起注册”。本阶段把动作清单从 `ui_actions.py` / prompt / `SupportView.js` 三处硬编码收口为 Python 注册表，并把前端所有业务写入口盘点登记；**没有新增任何 Python 写工具，也没有新增 Java 写接口/Controller/Service 改动**。

#### 注册表与参数/门禁

- 新增 `app/graph1/ui_action_registry.py`（唯一登记表，版本 `ui-actions-2026-12-22.1`）：
  - `ParamSpec` + `UiActionSpec`：每个 action 声明 `title/description/button_text`（卡片文案）、`params`（camelCase 参数白名单 + snake_case 自动别名/类型/必填/正则/枚举/数组 item_fields）、`evidence_kinds`、`planner_tools`、`planner_hint`、`gate`、`frontend_handler`、`agent_enabled/disabled_reason`、`covers`（覆盖的前端写入口）、`forbidden_claims`（回答硬校验词）。
  - 共登记 **24 张卡片，23 张启用，1 张按用户既有约束关闭**：
    - 订单：`cart_checkout`（仅结算当前购物车）、`buy_now`（**agent_enabled=false**，原因：用户明确约定 Agent 下单仅允许打开当前购物车结算，不开放立即购买；保留登记便于盘点/以后按产品开启）、`order_cancel/order_pay/order_receive/order_review/order_reorder`；
    - 售后：`after_sale_apply/after_sale_cancel/after_sale_return`；
    - 地址：`address_create/address_edit/address_delete/address_set_default`；
    - 优惠券/收藏：`coupon_claim`、`favorite_add`、`favorite_remove`、`favorite_shop_remove`；
    - 购物车/评价/秒杀/帮助：`cart_add`、`cart_manage`（覆盖修改数量/勾选/全选/删除单项/删除选中）、`review_useful`、`seckill_join`、`help_report`、`help_feedback`。
  - `covers` 覆盖静态前端全部业务写入口（API 写方法：createOrder/cancelOrder/payOrder/receiveOrder/createReview/reorder/applyAfterSale/cancelAfterSale/submitAfterSaleReturn/createAddress/updateAddress/deleteAddress/setDefaultAddress/claimCoupon/toggleFavorite/toggleFavoriteShop/addCartItem/updateCartItem/selectAllCart/removeCartItem/removeSelectedCart/markReviewUseful/submitSeckill/submitReport/submitFeedback/Detail.buy），由 `test_ui_action_registry.py` 强制校验无漏项。
  - 明确未登记为卡片的范围（在测试/文档说明）：登录/注册/退出（账号会话）、客服对话/消息已读（对话自身）、后台管理接口（非顾客端）；它们不属于顾客业务操作卡片。
- 新增 `app/graph1/ui_action_gates.py`：
  - 每个注册 gate 实现只读 evidence 校验，并可**补全参数**（如 `after_sale_apply` 缺省类型从预检证据补全；`coupon_claim` 从可领券列表唯一匹配/补全 `couponTemplateId/title`；`favorite_add/cart_add/review_useful` 从详情/评价证据补全 `productId`；`favorite_remove` 单条收藏补全 `productId`）。
  - 新证据门禁覆盖：优惠券（模板存在、标题匹配、已领取拒绝、多张匹配不锁定目标）、收藏（详情+收藏列表、已收藏/不在收藏夹拒绝）、购物车加购/管理（详情库存、购物车商品行匹配）、地址增删改/默认（地址簿存在、默认地址拒绝重复设置）、再次购买（已完成/已取消）、评价有用（评价页证据 productId/reviewId）、售后申请类型补全；纯页面打开型（秒杀/举报/反馈/收藏店铺）允许无只读工具/no evidence。
  - import 时强制校验“注册表引用的 gate 必须存在”。
- `app/graph1/ui_actions.py` 收口为门面：`UiActionProposal(action, params)` 统一结构（兼容旧扁平字段）、`normalize_ui_action` 按注册表校验并附带 `card` 元数据、`gate_ui_action` 调用注册 gate 并回写补全参数；未知/未开放 action 在归一化阶段拒绝。
- `ui_action_answer_guard.py` 改为**注册表驱动**：通用“已打开/已执行”声称 + 各 action 的 `forbidden_claims` 组合校验，新增卡片无需改该文件；无卡片时仍禁止假称“点击操作卡片”。
- Planner prompt 由注册表动态生成：`render_planner_action_catalog()` / `render_planner_prompt()` 把启用卡片目录、参数声明、先调用工具、必须证据、规划提示注入 `PLANNER_PROMPT` 的 `__UI_ACTION_CATALOG__` 占位；旧硬编码 9 类清单删除；prompt 版本升 `parser_v5` / `planner_v7` / `responder_v9`。
- 纯页面打开型卡片：`_validate_and_normalize_plan` 在有 `ui_action` 时允许 `steps=[]`；`verify_evidence` 空计划先做门禁，无 evidence 的纯页面卡片放行，需要 evidence 的卡片仍被拒绝（不会绕过校验）。

#### 前端（静态 JS，注册表下发文案 + 本地界面适配器）

- `SupportView.js`：删除 `SUPPORT_UI_ACTION_META` 第二份文案表；卡片标题/说明/按钮文案统一读取后端 `action.card`（缺失时通用兜底）；新增 `SUPPORT_UI_ACTION_HANDLERS` 注册全部 24 个 action handler，按 action id 分发；handler 只打开页面/弹窗/预置展示参数，不调用写 API。
- 新卡片界面落点与预置：
  - `coupon_claim` → `CouponPanel` 切到领券中心并高亮目标券（`Store.uiPreset`；用户点击立即领取）；
  - `cart_add` → `Detail` 预选规格/数量并滚到购买区（用户点击加入购物车）；
  - `cart_manage` → `CartDrawer` 打开并定位目标商品（用户操作数量/勾选/删除/全选/删除选中）；
  - `favorite_add` → `Detail` 定位收藏按钮（用户点击收藏）；`favorite_remove` → `FavoritesView` 商品列表定位（用户点击取消收藏）；`favorite_shop_remove` → `#/favorites/shops`；
  - `review_useful` → `Detail` 切评价区并定位评价（用户点击有用）；
  - `address_create/delete/set_default` → `AddressPanel` 分别打开新增表单/高亮目标地址（用户点击保存/删除/设为默认）；`address_edit` 原能力保留；
  - `order_reorder` → `OrderDetail` 新增“再次购买”按钮（已完成/已取消订单，点击后由原 `Orders.reorder` 加购并打开购物车）；`detail` 评价入口与 `OrderDetail` 的原能力保留；
  - `seckill_join` → `#/seckill`（用户选商品/地址并点击立即抢购）；`help_report/help_feedback` → 原 HelpCenter 举报/反馈弹窗（用户填写并点击提交）；
  - `buy_now` handler 保留（打开商品详情由用户点击立即购买），但注册表默认关闭不暴露给 planner。
- 预置仍使用一次性 `Store.uiPreset`，目标页消费后清空；新增定位高亮统一在 `pages.css`。

#### 验证（2026-12-22）

- 新增 `scripts/test_ui_action_registry.py`：24 卡片注册表契约/启停、planner 动态目录（不含 buy_now）、全部前端写入口 covers 覆盖、前端 handler 契约（读取 Java 仓 `SupportView.js` 校验全部 handler 与文案来源）、新卡片门禁（优惠券/收藏/购物车/地址/再次购买/评价有用/售后类型补全/纯页面打开）、注册表驱动回答硬校验、graph1 纯页面卡片空 steps 与优惠券门禁补全链路。
- 全部 **18 个** Python `scripts/test_*.py`（含 `test_graph1_postgres.py`；本地 checkpoint Postgres 已重新启动在 127.0.0.1:55432）通过；`test_ui_actions.py` 同步更新为 `planner_v7/responder_v9`。
- 前端改动的 9 个 JS 文件 `node --check` 通过（SupportView/OrderDetail/Detail/FavoritesView/CartDrawer/AddressPanel/CouponPanel/store/api）。
- Python 服务（真实 LLM）SSE 冒烟：
  - “我抢购的时候遇到问题，帮我打开限时秒杀页面看看” → `seckill_join`，卡片文案来自注册表；
  - “我要提交一个意见反馈” → `help_feedback`；
  - “我想取消收藏之前收藏的一个店铺” → 经 parser 管理页请求放行后返回 `favorite_shop_remove`（此前 parser 会追问“哪家店铺”，已在 parser 节点做列表/管理页类写操作确定性放行，并在 prompt 增补 parser_v5 规则）。
- Java 侧本轮无后端代码改动；Java 仓最近全量测试 **58/58** 通过（见 Java 仓 `docs/Agent-完成步骤清单.md` §二十七），Java 侧 `extra.ui_action` 持久化与 `action.card` JSON 透传兼容（JSON 结构新增 card 字段无需改库/改表）。
- 说明：`buy_now` 按用户先前“仅允许结算当前购物车下单”的明确约束保留登记但关闭；如需开放立即购买卡片需用户另行确认。

---

### 3.15 分级 Agent 写操作（Tier A 直写 + Tier B 聊天内确认卡片后写）（✅ 2026-12-22）

> 用户拍板采用「混合方案」并授权修改 Java 后端：低风险直接写、中风险聊天内二次确认后由 Agent 写、高风险/表单型继续走业务界面；审批 UX 选择**带“确认执行/取消”按钮的聊天内确认卡片**。本节为当前写操作口径，§3.13/§3.14 的“全部只开界面”均已按本节演进。

#### 1. 范围与分级（Python 注册表唯一事实来源，版本 ui-actions-2026-12-22.2）

- 共 **28** 个注册 action：**8 直写 / 8 确认后写 / 11 UI 交接 / 1 关闭（buy_now）**，启用 27。
- **Tier A 低风险直写（执行方式 agent_write_direct，无二次确认）**：`coupon_claim`、`favorite_add`、`favorite_remove`、`cart_add`、`cart_update_quantity`、`cart_set_selected`、`cart_select_all`、`review_useful`。
- **Tier B 中风险聊天内确认后写（agent_write_confirm）**：`order_cancel`、`order_reorder`、`after_sale_cancel`、`after_sale_return`、`address_delete`、`address_set_default`、`cart_remove`、`cart_delete_selected`。确认卡片展示只读 evidence 生成的业务摘要（订单/商品/地址/售后单/物流信息），用户点“确认执行”后生成用户消息并恢复 graph，点“取消”则不写。
- **UI 交接（不变）**：表单型 `after_sale_apply`、`order_review`、`address_create`、`address_edit`、`help_report`、`help_feedback`；高风险 Tier C `cart_checkout`、`order_pay`、`order_receive`、`seckill_join`、`buy_now`（仍关闭）；`favorite_shop_remove` 因后端无店铺收藏领域，仍保留 UI 交接（未开放写）。
- 原先合一的 `cart_manage` 拆分为 5 个 action（数量/勾选/全选/删除单项/删除选中），使直写与确认后写边界可审计；`review_useful` 支持 reviewId/reviewIndex 唯一匹配；`after_sale_return` 要求用户明确提供退货物流公司/单号；地址删除/默认支持 addressKeyword 由门禁唯一匹配。

#### 2. Python 侧实现

- `app/graph1/ui_action_registry.py`：`UiActionSpec` 新增 `execution/risk_level/write_handler`，`ParamSpec` 新增 `planner_visible`（内部参数如 cartItemId/cartItemIds 可被 gate 补全但不展示给 planner，也不接受 planner 注入）与 array item 类型校验；目录动态渲染每个 action 的执行方式。
- `app/graph1/ui_action_gates.py`：新增购物车 5 类门禁、评价按序号/id 唯一匹配、优惠券/收藏/地址目标唯一匹配；写前门禁仍只依赖只读 evidence，不可确定目标倾向拒绝/追问。
- `app/graph1/ui_actions.py`：action 产物新增 `execution/risk_level/action_id`（用于写幂等键）；`requires_user_confirm` 对直写为 false；`gate_ui_action` 重新归一化并保留 hidden 参数与 action_id。
- `app/graph1/ui_action_writes.py`：写执行器（16 个 handler）调用 Java `POST /internal/agent/writes/{action}`，使用 action_id 作为 Idempotency-Key；生成成功摘要、失败/不确定结果与写后售后证据；未知/异常返回结构化 write_result，不抛断 graph。
- `app/tools.py::_internal_agent_write_request`：带 JVM 内部鉴权、traceId、幂等键、指标打点；业务 400/not_found 为确定失败，超时/上游异常标记 `uncertain=true`。
- `app/graph1/node.py` / `graph.py` / `state.py`：新增 `State.write_result`；新增 `action_approval_prompt → action_approval_wait(interrupt)`（Tier B）与 `write_executor`；`verify_evidence` 无违规且 action 为写时按 execution 路由；写前再次执行门禁；Tier A 直写不弹卡片；审批拒绝走 finalize(CANCELLED) 且不写。
- 回答硬校验：`ui_action_answer_guard.write_result_answer_problems` 禁止失败/不确定写结果声称成功、要求失败解释或不确定指引；`after_sale_answer_guard` 接受 write_result 真实成功并在售后取消/退货物流完成后放行对应陈述（仍禁止未发生的退款到账/审核通过等），同时写后追加更新后的售后明细 evidence。
- Prompt：planner_v8 / responder_v10（parser_v5 未变）；planner 说明四种执行方式与目标/物流参数约束；responder 区分 UI 交接、write_result 成功、失败、不确定四种话术。
- 可观测性：新增 `agent_write_actions` 指标（action/execution/risk/outcome/error_code），observability 门面 `record_agent_write`。
- SSE：`stream.py` 新增 `approval`（Tier B 待确认，done 携带 approval 且不携带 ui_action）、`approval_resolved`（approved/rejected，done 携带 approval_resolution），成功 done 另携带精简 `write_result` 供前端刷新本地 Store。

#### 3. Java 侧写桥接（授权修改 Java 后端）

- 新增 `InternalAgentWriteController`：`POST /internal/agent/writes/{action}`，受 `PythonAgentInterceptor`（X-Internal-Token + X-User-Id）保护；必须带 `Idempotency-Key`。
- 新增 `InternalWriteService`：只接受白名单 16 个 action（A 8 + B 8，Tier C 不在内），按 action 分派并复用原 Service/Repository 校验：商品存在/规格/库存、优惠券已领取、购物车归属、售后状态机、地址归属、订单状态等；`cart_select_all`/删除选中行等保留当前状态校验；写入结果不返回完整手机号等敏感字段。
- 新增 `AgentWriteRepository` + `docs/sql/agent_write_request.sql`（本地 MySQL 已建表 `agent_write_requests`）：业务动作与幂等记录同一事务；`INSERT ... IN_PROGRESS` 冲突后 `SELECT ... FOR UPDATE` 校验 action + 参数 SHA-256，已成功同键同参重放缓存 JSON，同键异参抛业务错误，动作失败整体回滚允许重试。
- 现有 Service/Repository 增补：`FavoriteService.setFavorite`（幂等设收藏，避免 toggle 超时反向取消）、`ReviewsService.setUseful`（幂等设有用）、`AddressRepository.deleteAddressByIdAndUserId`、`CartRepository.findItemByIdAndUserId`；修复 `CartRepository.reorderOrders` 单商品订单日志 `e.get(1)` 越界；`InternalWriteService` 在订单再次购买前校验状态为已完成/已取消，购物车加购/改数量校验库存与 99 上限。
- 审批持久化：`agent_messages.extra` 支持 `approval`（待确认卡片，仅 pending action_write 落库）；`SupportRepository.resolveApprovalExtra` 在用户确认/取消后把旧消息 `extra.approval.status` 原地更新为 approved/rejected 并写 resolvedAt；`PythonAgentStream` 从 done 提取 approval、从 approval_resolution 更新；前端历史刷新后按钮不再可点。

#### 4. 前端审批卡片与刷新

- `SupportView.js`：新增聊天内确认卡片（标题 + 只读 evidence 摘要 + 确认执行/取消按钮 + 已确认执行/已取消终态），点击按钮以“确认执行/取消”作为用户消息走既有 SSE 链路；处理 approval/approval_resolved/done 元数据；写成功后按 action 刷新对应 Store（Favorites/Coupons/Cart/Orders/Address）。
- `api.js::mapSupportMessage` 透出 `extra.approval`；`pages.css` 新增审批卡片/按钮样式。
- 原 UI 交接 handler 仍保留（含历史消息兼容）；直写/确认后写不再下发 ui_action 卡片。

#### 5. 验证与当前环境

- Python：全部 **19 个** `scripts/test_*.py` 通过（含 `test_ui_action_registry.py`、新增 `test_ui_action_writes.py` 覆盖直写/失败兜底/确认暂停与恢复/取消/退货物流/SSE approval 协议/确认摘要）。
- Java：全量 **68/68** 通过（新增 `InternalWriteServiceIntegrationTest` 6 例：幂等重放/冲突、desired-state 收藏、购物车全套、归属校验、地址默认/删除、未知动作/缺幂等键；`PythonAgentStreamTest` 新增审批落库/确认更新 2 例；`SupportRepositoryExtraIntegrationTest` 新增原地更新审批 1 例）。
- 真实联调：Java 8080 与 Python 8000 已用最新代码启动；Python `execute_write_action` 经真实 Java `/internal/agent/writes/favorite_add|favorite_remove` 成功（HTTP 200，返回 ok=true），测试数据已清理。静态前端 `node --check`（SupportView/api/store）通过。
- 部署注意：其他环境需执行 `docs/sql/agent_write_request.sql`；本次未在真实浏览器逐一点击审批卡片；真实 LLM 全链路（含审批确认恢复）尚未跑，机器人侧由 fake LLM/fake 写桥接 + Java 集成测试 + Python→Java 写桥接冒烟覆盖。
- **未闭环/需后续拍板**：Java 后端当前没有店铺收藏领域（无 shop/store 表与 API，前端 `getFavoriteShops/toggleFavoriteShop` 既存 404）；用户此前同意的“补收藏店铺只读接口”无法凭空实现，故 `favorite_shop_remove` 暂不纳入 Agent 写，仍为 UI 交接。若要做，需要另立店铺表/收藏关系/查询接口与前端联调，属于独立需求。


### 3.16 操作卡片完成后只移除卡片、保留 Agent 回复消息（方案 C，覆盖全部卡片）（✅ 2026-12-22）

> 用户拍板：操作完成后卡片直接从对话中移除（方案 C），范围覆盖全部操作卡片。用户进一步明确：**只移除卡片本身，不得移除 Agent 回复消息**。覆盖对象包括全部 UI 交接卡片（下单/立即购买/支付/确认收货/评价/售后申请/售后取消/退货物流/新增地址/编辑地址/删除地址/设默认地址/收藏店铺/秒杀/举报/反馈/优惠券/收藏/购物车/评价有用等历史卡片）以及聊天内审批卡片；Agent 回复正文、用户消息、会话预览全部保留。

#### 1. 后端移除与持久化

- `SupportRepository` 新增：
  - `retireOperationCard(conversationId, messageId)`：以 `UserContext` 校验会话归属、仅允许操作当前用户会话中 `role=assistant` 且 `extra` 含 `ui_action` 或 `approval` 的消息；**只从 `extra` 中移除卡片字段（ui_action / approval），不删除消息行，正文与 `last_message` 保持不变**；`extra` 移除后为空则置 NULL；跨用户/跨会话拒绝。
  - `removeApprovalCardMessage(conversationId, userId, approvalId)`：审批确认/取消完成后按 `extra.approval.id` 找到原审批提示消息并只移除卡片的 `approval` 字段，保留 Agent 回复正文；重复移除幂等返回 false。
  - 原先 `resolveApprovalExtra` 原地更新审批状态的做法已被“移除卡片字段、保留消息”替代；历史遗留的已确认/已取消审批消息由前端读取时仅清空卡片展示，保留消息正文。
- 新增接口 `DELETE /api/support/conversations/{conversationId}/messages/{messageId}/card`（`SupportController/SupportService/SupportServiceImpl`），跨用户/跨会话拒绝。
- `PythonAgentStream` 在 done 帧发现 `approval_resolution` 时调用 `removeApprovalCardMessage`，保证即使用户刷新/离页，服务端历史中的审批卡片也被移除，Agent 审批提示正文仍保留。

#### 2. 前端写成功 → 卡片收尾链路

- `api.js::request`：非 GET 请求成功后广播 `sg:api-write-success`（method + path）；新增 `API.retireSupportCard(conversationId, messageId)` 调后端删除接口。
- `store.js`：新增业务写操作路径匹配（25 条 `OPERATION_PATH_RULES`）与 `OPERATION_CARD_ACTIONS` 映射；`Store.operationCards` 保存已点击、待业务完成的卡片上下文（支持多个、最多 10 个、2 小时过期）。写成功事件到来时，按最近匹配移除对应上下文、调用 `API.retireSupportCard`，并广播 `sg:operation-card-removed`。
  - 覆盖映射包括：create_order→cart_checkout/buy_now；pay/receive/review→order_pay/order_receive/order_review；aftersales→after_sale_apply/cancel/return；addresses→address_create/edit/delete/set_default；coupon/favorite/cart/review_useful/reorder/seckill/report/feedback 等全部写入口。
- `SupportView.js`：UI 卡片点击成功后把 `{conversationId, messageId, action, actionId, openedAt}` 记入 `Store.operationCards`（handler 失败返回 false 不记录）；监听 `sg:operation-card-removed` 时把对应消息的 `uiAction/approval` 置空，**消息本身保留**。
- 审批卡片：`approval_resolved`/`done.approval_resolution` 到达时把本地该消息的 `approval` 置空（消息正文保留）并调用后端卡片移除接口；Java 侧同时兜底移除卡片字段。
- `api.js::getSupportMessages` 兼容历史数据：对 `approval.status` 非 pending 的已完成审批消息只清空 `approval` 卡片展示，保留 Agent 回复消息正文。
- 全部 UI 交接 handler 在缺少参数/无选中商品等失败分支返回 `false`，确保不记录无效“待完成”上下文。

#### 3. 验证与注意

- Java：全量 **68/68** 通过；新增/调整 `SupportRepositoryExtraIntegrationTest`（移除审批卡片字段但保留 Agent 回复与会话预览、UI 卡片仅本人可移除、重复移除幂等）、`PythonAgentStreamTest`（done 帧 approval_resolution 触发移除审批卡片字段，共 7 组）。
- Python：19 个 `scripts/test_*.py` 全部通过；`test_ui_action_registry.py` 前端契约新增检查：全部 UI 交接 action 都在 `store.js` 的移除映射中、写成功事件/retireSupportCard/operationCards/本地移除链路均存在。
- 前端 `api.js`、`store.js`、`SupportView.js` `node --check` 通过。
- 未在真实浏览器逐一点击验证写成功→卡片消失；本轮未启动 Java 服务（当前 8080 为 IntelliJ 运行配置启动的进程，非本轮启动，未干预）；Python 8000 未改动。


### 3.17 用户画像持久化（Java/MySQL 主数据 + 显式偏好/会话约束/行为推断 + Outbox/Kafka，方案 B）（✅ 2026-12-23）

> 用户拍板：① 画像主数据放 Java/MySQL，Python 只走内部接口；② 用户明确显式偏好 + 当前会话约束 + 行为推断同时做；③ 直接引入 Outbox + Kafka；④ 治理采用 **B**：按现有服务协议默认可生成长期画像，暂不强制单独同意，但仍提供查看/清除接口。用户此前“不改 Java 后端”的约定在本画像范围内被明确覆盖。

#### 1. 数据与归属

- MySQL 新增 `docs/sql/user_profile.sql`（本机已执行）：
  - `user_profile`（版本/时间）、`user_profile_entry`（`entry_type=explicit|inferred`、attribute/attribute_label/value/confidence/evidence_count/source/expires_at）、`user_profile_evidence`（显式偏好证据，来源幂等）、`user_behavior_daily`（按日/指标/维度的行为增量，行为推断用）。
- MySQL 新增 `docs/sql/user_profile_open_attributes.sql`（本机已执行；`user_profile.sql` 同步为最新全量结构）：`user_profile_entry.attribute_label` + `user_profile_attribute` 开放属性注册表（`attribute_key/attribute_label/value_type/cardinality/sensitivity/source`，按 key 与中文 label 唯一键自动合并，无 pending/人工审核）。
- MySQL 新增 `docs/sql/user_memory.sql`（本机已执行）：`user_memory`（user_id/memory_type/content/content_hash/source_id/source_conversation_id/source_turn_id/status；按 user_id+source_id 幂等，MySQL 为语义记忆权威元数据）。
- Java 新增 `UserProfileService/Impl`、`UserProfileRepository`、`InternalProfileController`（`/internal/profile` GET/POST preferences/POST clear，内部鉴权）、`ProfileController`（`/api/profile` GET/DELETE，JWT 当前用户）。
- 治理方案 B：显式偏好按服务协议默认写入长期画像，不检查单独同意；`DELETE /api/profile` / 内部 clear 清空画像主数据、证据和行为统计（不删除订单/评价/商品等源数据）。
- 属性开放（用户确认，替代原固定白名单）：不再限制属性枚举；Agent 根据用户输入动态给出 `attribute/attribute_label/cardinality/value/evidence`，Java 自动登记开放属性并直接生效，无 pending 审核；服务端仅做结构校验（key 正则、value/label 长度）、证据/置信度校验与敏感信息黑名单（密码/验证码/银行卡/证件号/手机号/邮箱/详细住址等），同中文 label 自动归并到 canonical key；单值/多值由 cardinality/注册表决定，单值新值覆盖旧值；每次失败整体拒绝，证据+条目同事务；证据唯一键保证同来源重试幂等。
- 每用户画像容量（用户确认 60 条，配置 `${app.profile.max-entries:60}`/`PROFILE_MAX_ENTRIES`）：显式+推断合计超过 60 时按贡献度从低到高淘汰上限的 1/3（20 条，剩余约 40 条）；贡献度 = 显式偏好 100 + confidence×30 + min(evidence_count,20)×3 + 最近证据 ≤30 天 +20 / ≤90 天 +10；同分淘汰最旧条目；先清理过期推断标签；写入和推断标签重建后都会触发容量治理；name 等无永久保护，统一按贡献度参与淘汰（推荐规则已确认）。
- 行为推断消费者：`ProfileBehaviorConsumer`（`profile-behavior-v1`）在 `consume_log` 幂等 + 事务内累计 `user_behavior_daily` 并重算 `category_interest` 推断标签；同时 bump `user_profile.version`。
- 行为事件来源（完整覆盖）：现有订单 `order.created/order.paid` Outbox 事件 + 新增 `ProfileEventPublisher` 在业务事务内发：
  - `user.favorite.added/removed`（FavoriteServiceImpl）；
  - `user.cart.item_added/removed/updated`（CartServiceImpl；改数量按 deltaQuantity、删除选中行逐项记录）；
  - `user.review.created`（ReviewsServiceImpl）；
  - `user.after_sale.applied/canceled/return_submitted`（AfterSaleServiceImpl）；
  - `user.coupon.claimed`（CouponsServiceImpl）；
  - `user.address.created/updated/deleted/set_default`（AddressServiceImpl + Agent 直删地址桥接）；
  - 全部通过 `@Transactional(propagation=MANDATORY)` 保证业务成功=事件必达。
- 行为日统计维度：order（件数）、favorite（±1）、cart_add（加购/删除/改数量 delta）、review、after_sale（按售后类型）、coupon_claim、address_change（按动作）；`category_interest` 推断标签仍按近 90 天加权（order×3、favorite×2、cart_add×1、review×2；score>=3；Top5；置信度上限 0.95；90 天过期）。售后/领券/地址等非偏好行为已进入同一 `user_behavior_daily` 管道，可供后续扩展更多标签。
- Outbox + Kafka：复用 `outbox_event`/`OutboxRelay`/`consume_log`/Kafka 工厂；`KafkaOutboxPublisher` 按 `aggregate_type=USER` 路由独立 topic `user-behavior-events`（订单仍 `order-events`）；`KafkaProfileEventListener` 独立消费组/DLT（`application.yaml` 新增 `app.kafka.profile-topic/profile-dlt-topic/profile-consumer-group`）；`KafkaProfileEventListener` 仅在 `app.outbox.mode=kafka` 生效。**默认仍是 `in-process`，要实际走 Kafka 需设置 `OUTBOX_MODE=kafka` 并确保 broker/topic 可用**；in-process 模式由 `OutboxMessageDispatcher` 直接调用同一消费者（本地测试路径）。

#### 2. Python 侧流程

- 显式偏好：`Intent` 新增 `explicit_preferences`（`ProfilePreference`），parser prompt 升 **parser_v8**，仅当用户明确表达长期稳定偏好/要求记住时抽取，每项含 attribute/attribute_label/value/cardinality/confidence/evidence，证据必须逐字来自用户本轮原话；`_normalize_intent` 动态规范化属性 key（保留语义 snake_case；无 ASCII 时用 `attr_<sha1(label)>` 稳定兜底）、证据子串/置信度>=0.6、敏感黑名单校验，不合法直接丢弃，不再按固定属性枚举过滤。
- 显式偏好兜底与开放属性：`parser_v8` 明确支持开放属性示例（如 name/pet/allergy/favorite_color）与自然中文 label；Python 确定性兜底：`我叫/叫我`→name（单值）、`喜欢养宠物`→pet=养宠物、`记住，我喜欢X`→hobby，均用原话片段作 evidence，并替换同证据的 category=pet_supplies 等内部枚举码；Python 渲染画像直接使用 Java 返回的 attributeLabel，不再维护静态属性字典。
- 落库：`finalize` 在成功/澄清轮次通过 `tools.save_explicit_preferences` 调用 Java `POST /internal/profile/preferences`（`source_id=conversation:{cid}:turn:{turn_id}`，超时 2s，失败只记日志不影响回答）；Python 不直连 MySQL。
- 会话约束：沿用 parser 的 `IntentConstraints`（category/price_min/max/scene/attributes/brand/recipient），`derive_focus` 将其合并进 Redis focus 的 `constraints`（新值覆盖、attributes 去重合并、TTL 30 分钟）；`render_constraints_block` 注入 parser/planner/responder；planner/responder 当前轮用 `merge_constraints(focus, intent)` 覆盖旧约束，避免“旧预算300+新预算500”冲突。
- 画像注入：`stream.chat_stream` 每轮开始调用 `tools.fetch_user_profile_snapshot`（GET `/internal/profile`，短超时 0.5s，失败降级无画像），通过 runtime context `profile` 传图；planner/responder 通过 `render_profile_block` 注入显式偏好（≤12 条）与推断标签（≤5 条，标注“行为推断仅参考”），当前用户消息优先、不触发工具/写操作。
- Prompt 相关：planner_v8/responder_v10 不变，parser_v5→v6（显式长期偏好抽取规则）；画像/约束指令放在渲染 block，不增加静态 prompt 版本。

#### 2.1 Milvus 语义记忆层（与会话摘要）

- MySQL `user_memory`（`docs/sql/user_memory.sql`，本机已执行）+ Java `UserMemoryService/Impl`、`UserMemoryRepository`、`VO/UserMemoryVO`、`DTO/UserMemorySaveRequest/UserMemoryResolveRequest`、`InternalProfileController` 新增 `POST /internal/profile/memories`、`POST /internal/profile/memories/resolve`；Java 校验 memory_type 白名单、内容长度、敏感信息（手机号/邮箱/证件号）并做 `(user_id, source_id)` 幂等。
- Python 新增 `app/semantic_memory.py`：
  - `SEMANTIC_MEMORY_ENABLED` 默认开启；Milvus 集合 `user_memories`（id varchar 主键、user_id INT64、vector 1024 维、memory_type/content/source_id/created_at）懒创建并 AUTOINDEX/COSINE；已加入 `app/milvus.py` 预加载集合列表。
  - 写：finalize 成功/澄清轮次通过注入的 `default_memory_store` 异步后台任务（不阻塞回答）→ LLM 结构化摘要（禁止敏感信息、审批确认等无信息文本跳过）→ Java `POST /internal/profile/memories` 落 MySQL 权威元数据 → embedding → Milvus upsert（memoryId 对齐）；任何一步失败只记日志。
  - 读：`chat_stream` 每轮开始时以用户消息 query 调用 `search_user_memories`（超时 0.5s 与画像并发加载、失败降级空）；embedding → Milvus 按 `user_id` 过滤 topK + 相似度阈值 → 候选 id 调 Java `POST /internal/profile/memories/resolve` 仅保留 ACTIVE 且属于当前用户的记忆 → `render_memories_block` 注入 planner/responder（最多 5 条，标注“语义记忆片段/非用户发言/当前消息优先/不触发工具”）。
  - 清除：Java `/api/profile` DELETE 与 `/internal/profile/clear` 清除 MySQL 画像/证据/行为统计/user_memory，并 best-effort 调用 Python 新增 `POST /internal/profile/memory/clear`（新增 `app/routes/internal.py`，校验 X-Internal-Token + X-User-Id）删除 Milvus 该用户向量；向量异常残留由读取时 Java resolve 回表过滤兜底。
- 未执行：真实 Kafka broker、真实 LLM 摘要、Java→Python 内存清理内网联调、失败重试/重放；`test_semantic_memory.py` 用临时 Milvus Lite 实测集合创建/写入/检索用户过滤/删除，并用 fake 客户端验证摘要/召回回表/写入链路。

#### 3. 计数与指标

- 行为日统计维度：`order`（下单/支付按商品件数）、`favorite`（±1）、`cart_add`（加购+/删除-）、`review`（+1）；按 `stat_date + metric + 维度(类目)` upsert。
- 画像指标：`profile.preferences.updated`、`profile.behavior.events`、`profile.tags.recomputed`、`profile.cleared`；沿用现有 Outbox backlog/消费错误指标。
- 推断标签规则不是简单总数：按 90 天窗口加权打分，阈值、Top5、过期时间均为确定性规则，后续可调参并增加离线评测。

#### 4. 验证与当前限制

- Python：**23/23** `scripts/test_*.py` 通过；`test_profile_memory.py`（focus 约束合并/覆盖、显式偏好证据校验、finalize 调 Java 内部接口、画像/约束渲染、画像客户端失败降级）、`test_semantic_memory.py`（临时 Milvus Lite 集合/写入/用户过滤/删除 + 语义召回回表/写入链路/敏感信息拦截）、`test_intent_router.py`（三层路由/规则/embedding 候选/LLM 门槛/clarify/图集成/Agent 工具权限）、`test_agent_subgraphs.py`（阶段二独立子图/独立 thread/槽位/工具参数裁剪/调度器/clarify 轻量图/stream 接入）。
- Java：**81/81** 测试通过（19 个测试类）；`UserProfileIntegrationTest` 8 例覆盖显式偏好幂等/校验/单值覆盖、姓名/爱好/动态属性自动注册与同 label 归并、开放属性无 pending、60 条上限超限按贡献度淘汰 20 条、行为消费幂等与推断标签、语义记忆元数据幂等/校验/清除、售后/领券/地址/购物车改数量事件统计、清除画像；`KafkaOutboxPublisherTest` 覆盖 USER 路由画像 topic、ORDER 保持订单 topic。
- 当前未执行：真实 Kafka broker/`OUTBOX_MODE=kafka` 端到端、真实 LLM 提取显式偏好/语义摘要；Java 8080 仍为 IntelliJ 启动的进程，需要重启该运行配置加载新字节码；Python 8000 需重启加载 parser_v8/画像与语义记忆注入；旧同步 `/agent/chat`（legacy graph）未接画像注入，当前画像注入仅接入 graph1 流式主链路。
- **前端范围（用户确认）**：画像定位为 Agent 根据聊天与业务行为在后台维护的长期记忆，**不做“我的画像”前端页面/入口/清除按钮**；前端不展示画像内容。后端 `GET/DELETE /api/profile` 仅作为画像治理 API 保留（供账号/运维/合规按需调用），不接前端 UI。
- 语义记忆写入为 finalize 后台 best-effort（`SEMANTIC_MEMORY_ENABLED` 默认开启）；MySQL `user_memory` 先落权威元数据，Milvus 写入失败只记日志（不会阻塞回答）；Milvus 检索候选必须经 Java resolve 回表 ACTIVE 校验，清除/过期向量不会注入。
- 当前限制：售后/领券/地址行为已进入 `user_behavior_daily`，但目前只有类目偏好（order/favorite/cart_add/review 加权）生成 `category_interest` 推断标签，其他行为暂只统计；真实 Kafka broker 与 Java→Python 清理内网联调、真实 LLM 记忆摘要/画像抽取、后台任务失败重试/重放机制尚未执行（当前写入失败只记日志，可后续补 outbox/重试队列）；开放属性目前按 key/中文 label 精确归并，尚无基于 embedding 的离线同义属性合并任务；每用户条目上限已约束，但 `user_profile_evidence` 审计证据表未设上限（后续可按用户/时间归档）；同意治理按方案 B 暂不强制单独同意。

### 3.18 三层意图路由（阶段一：router 选 Agent，执行/安全门禁复用 graph1）（✅ 2026-12-23）

> 用户拍板：Agent 清单=导购/订单/售后/优惠券/账户(购物车/收藏/地址)/闲聊其他；订单取消、确认收货等写操作归订单 Agent，地址写操作/购物车/收藏归账户 Agent；**没有 embedding 召回就直接 clarify**；第一阶段先加三层 router + 每 Agent 独立 prompt/tool 配置，执行图与安全门禁复用 graph1；第二阶段再拆独立子图/独立上下文与更细槽位/工具裁剪（本轮未做）。

**实现文件**：

- `app/graph1/agents.py`：Agent 注册表（6 个 Agent：`shopping_agent` / `order_agent` / `after_sale_agent` / `coupon_agent` / `account_agent` / `general_agent`）；每个 Agent 独立配置允许的 goal、只读工具 `allowed_tools`、UI action `allowed_actions`、典型表达 examples、parser/planner/responder prompt 片段。覆盖全部 15 个 parser goal（preview 由订单/账户共享）。
- `app/intent_rules.yaml`：L1 高精度确定性规则（版本 `intent-rules-v1`，优先级排序）；售后 > 试算 > 优惠券 > 账户/地址 > 订单 > 导购 > 闲聊；订单取消/确认收货等写操作命中订单规则；地址/购物车/收藏命中账户规则。
- `app/graph1/router.py`：三层路由编排：
  - L1 `match_rule`：命中即返回 `layer=rule, confidence=1.0`，跳过 embedding/LLM；
  - L2 `IntentExampleIndex`：Milvus 新集合 `intent_examples`（id/agent/example/vector 1024/AUTOINDEX COSINE/version）；Agent 示例首次启动自动 seed（`main.py` lifespan 预热，失败只告警）；用户消息 embedding 召回默认 topK=8 个示例，按 Agent 去重聚合最多 3 个候选；
  - L2 无召回/索引异常/embedding 失败：**直接 clarify**，不调用 L3（用户明确策略）；
  - L3 `AgentRouteResult` 结构化分类：LLM 只能在 L2 候选 Agent 中选择，输出 agent/confidence/reason；校验 agent 必须在候选内；`confidence > 0.80`（严格大于，默认阈值）才路由，否则 clarify；
  - clarify：确定性文案列出候选业务类型（无召回时给业务类别提示），不调用任何工具、不写业务数据；clarify 结果通过合成 Intent 进入既有 `clarify` 节点并 `final_status=CLARIFIED`。
- `app/graph1/graph.py` / `node.py` / `state.py`：
  - `build_graph(router=None)`：`router is not None` 时在 `prepare` 与 `parser` 之间插入 `router` 节点并条件路由 `parser/clarify/fallback`；`router=None` 保持旧单图路径（既有测试/legacy 兼容）；
  - State 新增 `agent/route_layer/route_confidence/route_candidates/route_clarify_question`；`prepare` 每轮重置；
  - 独立 Agent prompt：parser 追加 `parser_addon`，planner 追加 `build_agent_planner_policy`，responder 追加 `responder_addon`；
  - 独立工具/卡片配置：`render_planner_prompt(allowed_actions, allowed_tools)` 裁剪 planner 工具清单与 UI 卡片目录；planner 校验层强制 `allowed_tools`/`allowed_actions`，越权直接 planner_invalid（reason=`agent_permission_denied`）；parser 的 goal 超出当前 Agent 范围时 fail closed 到澄清；
  - 执行器、Tier A/B/C 写审批、UI 交接、证据门禁、当前消息覆盖旧约束、画像/语义记忆注入全部复用原 graph1。
- 运行时：`app/graph1/runtime.py` 构造 `IntentRouter(classifier_llm=llm.with_structured_output(AgentRouteResult))` 并传入 `build_graph(router=...)`；`app/main.py` 启动预热意图示例索引。
- 可观测性：`app/metrics.py` 新增 `agent_intent_route_decisions_total{layer,agent,outcome}`、`agent_intent_route_duration_seconds{layer}`、`agent_intent_route_confidence`；`observability.record_intent_route` 统一打点。
- 测试：新增 `scripts/test_intent_router.py`（22 个 Python 测试脚本之一）覆盖 Agent 清单/全 goal 覆盖/规则优先级、L1 短路、L2 无召回直接 clarify（不调 LLM）、候选 topK 限制、L3 >0.80 路由与 0.80 边界 clarify、越界/异常 clarify、临时 Milvus Lite `intent_examples` 建集合/seed/召回/幂等、图集成 clarify 不进 parser/planner、Agent 独立 prompt/工具/卡片裁剪、越权工具拒绝与 fallback。

**当前限制 / 待第二阶段**：

- 仍然是一个 LangGraph 图（router 只选 Agent，parser/planner/executor/responder 共用 graph1 节点），未拆独立子图、独立 checkpoint/上下文；
- 未做 per-Agent 细粒度槽位抽取（仍是统一 Intent/Plan schema）、未做更细的工具参数裁剪；
- 规则/示例索引为版本化静态 seed；意图示例索引更新需重建（当前首次为空自动 seed，已有集合只 load）；没有离线同义/误路由评测集与 threshold A/B 校准；
- 真实 LLM 路由/真实 embedding 的端到端冒烟未执行（用 fake classifier/embedding 与临时 Milvus Lite 验证）；规则匹配只作用于当前用户消息，不引用会话历史；
- 旧同步 `/agent/chat`（legacy graph）未接入 router，router 仅在 graph1 流式主链路生效；
- 启动预热依赖 Milvus/embedding 可用；失败只告警，首次路由按无召回直接 clarify 降级。

### 3.19 三层意图路由第二阶段：独立子图/独立上下文/槽位抽取/工具参数裁剪（✅ 2026-12-23）

> 用户拍板：**每个 Agent 独立 checkpoint thread**；公共 `profile_extract` 继续负责 `explicit_preferences`/会话约束，Agent `slots` 只负责业务执行字段；工具/参数违规**硬拒绝**并走既有 planner fallback/clarify，不静默忽略或自动补齐。

**实现文件与机制**：

- `app/graph1/agent_slots.py`：6 个 Agent 专属槽位 Pydantic schema（`ShoppingSlots` / `OrderSlots` / `AfterSaleSlots` / `CouponSlots` / `AccountSlots` / `GeneralSlots`）；`build_agent_parse_model(agent_id)` 动态生成 "Intent 公共字段 + slots" 的 parser 结构化输出模型；`render_slot_prompt` 注入 parser prompt。公共 `Intent` 的 `goal/normalized_query/references/clarification/explicit_preferences/constraints` 不变，画像抽取不拆不复制；parser 输出将 `raw.model_dump()["slots"]` 写入 `state.intent["slots"]`，planner payload 可见业务槽位。
- `app/graph1/agents.py`：`AgentConfig` 新增 `tool_args`（工具名→允许参数集合）；订单/售后/账户等工具的允许参数按 Agent 逐一裁剪（如订单 `list_my_orders(status,page,size)`、`get_order_detail(order_no)`、`preview_order(items,coupon_id)`）；新增 `filter_focus_for_agent`：导购/订单/售后/账户保留业务商品焦点，优惠券仅保留会话约束，闲聊不暴露业务焦点。
- `app/graph1/graph.py`：`build_graph(fixed_agent=...)` 支持固定 Agent 独立编译；新增 `build_clarify_graph` 轻量图（router clarify → finalize，无 Agent thread）；`GraphContext` 增加 `conversation_focus` / `route_clarify_question`。
- `app/graph1/node.py`：
  - `make_prepare_node(fixed_agent)` 固定当前 Agent；`make_router_clarify_node` 输出 clarify 文案并 `final_status=CLARIFIED`；
  - parser 追加当前 Agent 槽位 prompt；保留公共 `explicit_preferences`/fallback 逻辑；
  - `_validate_and_normalize_plan` 新增 `allowed_args`：step 工具参数不在该 Agent 白名单时抛 `当前 Agent 不允许使用工具参数: ...`，映射为 `planner_invalid / agent_arg_forbidden`；工具/action 越权仍 `agent_permission_denied`；
  - finalize 从 `context.conversation_focus`（无则 `focus`）落会话焦点，Agent prompt 使用 `context.focus` 过滤视图，兼顾独立上下文与会话连续性。
- `app/graph1/dispatcher.py`：新增 `AgentDispatcher` / `agent_thread_config`：
  - thread_id = `conversation:{cid}:agent:{agent_id}`，每个 Agent 独立 checkpoint/消息/中断；
  - 每轮先扫描各 Agent thread 是否有挂起 HITL interrupt → 有则直接 `Command(resume=user_message)` 恢复对应 Agent，不重新意图路由；
  - 无挂起时跑三层 router；clarify 走 `build_clarify_graph`（无 Agent thread）；命中 Agent 时：
    - 该 Agent thread 已有消息 → 只追加当前用户消息；
    - 新 Agent thread → 用 DB 最近历史初始化（保留基本跨会话指代）；
  - 过滤 focus：`context.focus` 为 Agent 视图，`context.conversation_focus` 为完整会话焦点（finalize 落盘用）；profile/memories 仍为用户级公共上下文；
  - 记录 `pending_interrupt` 路由指标。
- `app/graph1/runtime.py`：
  - 为 6 个 Agent 各自生成 parser schema（`build_agent_parse_model`）并独立编译子图（`build_graph(fixed_agent=...)`，共享同一个 checkpointer/连接池但 thread 独立）；构建 clarify 轻量图与 `AgentDispatcher`；
  - 保留第一阶段统一图作为 `get_graph()` 兼容入口/测试入口，生产流式改走 `get_dispatcher()`；`main.py` 预热 router 示例索引不变。
- `app/routes/stream.py`：`chat_stream` 默认使用 `graph_runtime.get_dispatcher()`；`sse_events` 识别 `resolve_run`（新调度器）并合并 `context_extra`（过滤 focus/conversation_focus/route_clarify_question），无 `resolve_run` 的旧 FakeAgent/旧单图继续走 `prepare_run`，测试与 legacy 路径兼容。
- 测试：新增 `scripts/test_agent_subgraphs.py`（23 个脚本之一）：每 Agent slots schema + 公共 explicit_preferences 保留、fixed_agent 独立图、订单/导购独立 checkpoint thread 互不写入、dispatcher 新老 thread 输入、独立 focus 视图、HITL 挂起直接 resume、clarify 轻量图、sse_events dispatcher 上下文透传。

**当前限制 / 后续**：

- 独立 thread 的跨 Agent 上下文仅通过“新 thread 用 DB 最近历史初始化 + Redis focus 商品焦点 + Java 画像/语义记忆”衔接；已有 Agent thread 不实时同步其他 Agent 的对话消息，尚无跨 Agent 交接摘要/事件总线；若用户切换回旧 Agent 需要最新其他业务上下文，后续需加显式 handoff summary；
- Agent 子图复用 graph1 通用节点集合（按 fixed_agent 固定 Agent/权限），不是完全不同的节点图；第二阶段只做独立编译图 + 独立 thread + Agent 槽位/工具参数裁剪；
- 真实 LLM parser slots/planner 与真实 Postgres 多 thread HITL 端到端未执行（用 fake LLM + InMemorySaver 验证）；`clarify` 轻量图无 checkpointer，clarify 不落 Agent thread；
- 旧同步 `/agent/chat`（legacy graph）未接 dispatcher；`get_graph()` 仍返回第一阶段统一图用于兼容测试，生产流式使用 `get_dispatcher()`。

### 3.20 根因修复：L3 增加 business / no_business 路由轴（✅ 2026-12-23）

> 背景：“我家养有一条拉布拉多犬”被 clarify 列出账户/导购/订单三类业务候选。根因不是缺少 general 示例，而是 L3 缺少“非业务”路由轴：个人陈述/闲聊/仅记录被强制塞进 topK 业务候选，候选不匹配则低置信 clarify；同时 clarify 跳过 Agent parser，画像信息丢失。用户明确拒绝继续堆 general 示例。

- `app/graph1/router.py`：
  - `AgentRouteResult` 新增必需字段 `route: Literal["business","no_business"]`；L3 prompt 先判断 business/no_business，再在业务候选中分类：
    - `no_business`：闲聊、问候、自我介绍、陈述个人信息/家庭/宠物/喜好/经历、仅记录等无业务请求 → 直接 `general_agent`，不受 L2 topK 业务候选限制；no_business 不应用 0.80 阈值（confidence 仅记录判断置信度）；
    - `business`：用户明确办理业务 → 只能在 L2 topK 业务候选中选择，`confidence > 0.80` 才路由，否则 clarify；业务意图明确但候选都不匹配/agent 越界 → clarify；
  - L2 topK 候选聚合明确排除 `general_agent`（topK 只服务业务路由）；召回为空/异常时仍保留原策略：直接 clarify，不调用 L3；
  - `RouteDecision` 新增 `route` 字段；L1 general_greeting 规则命中标记 `no_business`；router 节点/State/dispatcher context 增加 `route_kind`；AgentDispatcher 为 no_business 选择 `general_agent` 独立 thread（`conversation:{cid}:agent:general_agent`），并传入 `route_kind=no_business`；
  - 该修复不依赖补充示例：无论个人信息表达如何，只要进入 L3 即可被识别为 no_business 并进入 general_agent；general_agent 的公共 parser 仍负责 explicit_preferences（画像提取），因此“拉布拉多犬”可进入画像。
- 测试更新：`test_intent_router.py` 新增 no_business 用例（即使 confidence=0.30，即使 general 不在业务候选、候选仅 order/shopping，也直接 general_agent 且不 clarify；L3 prompt 含 business/no_business 判定）；`test_agent_subgraphs.py` 新增 dispatcher no_business → general_agent 独立 thread、focus 视图为空、route_kind=no_business 断言；Python 全量 **23/23** 通过。
- 边界：本轮未改变“召回为空/召回异常直接 clarify”的既有策略；公共 profile_extract 仍保留在各 Agent parser（general_agent 路径会执行），clarify 业务路径仍跳过 parser（若需要 clarify 时也抽取画像，需后续把 profile_extract 完全前移为独立公共节点）。

### 3.21 修复：UI action 必须由用户明确请求，否则按闲聊处理（✅ 2026-12-24）

> 现象：“我家养有一条拉布拉多犬”返回“操作引导信息校验异常，请稍后再试。”；checkpoint 显示 general_agent、route_kind=no_business、parser 已抽出 `pet=拉布拉多犬`，但 planner 输出 `plan=[] + ui_action=help_feedback`，responder 正常闲聊、finalize 因回答校验失败跳过画像保存。

**根因**：

- `general_agent` 允许 `help_report/help_feedback`，planner 对普通个人信息陈述幻觉出一个纯 `open_page` action；
- `gate_open_page` 只检查参数不检查用户是否请求；action 进入 responder 后，`ui_action_answer_guard` 发现回复缺少点击入口/用户确认引导，判 `ui_action_answer_invalid` → fallback 文案；
- 回答失败导致显式偏好未落库。

**结构性修复**：

- 新增 `app/graph1/ui_action_requests.py`：每个启用 UI action 声明显式用户请求模式（`help_feedback` 需反馈/意见/建议，`help_report` 需举报等）；未知 action 默认拒绝；支持从 `intent.slots.topic` 补充 feedback/report 判断；
- `node.py` planner：
  - 按当前用户消息 + intent slots 计算 `requested_ui_actions`，planner prompt 只暴露本轮明确请求的 action 目录（没有明确 action 时目录为空，按闲聊回答）；
  - `build_agent_planner_policy` 增加“本轮明确请求的 UI action；没有明确 action 必须 ui_action 留空”的强约束；
  - 即使 LLM 仍输出未请求的 action，normalize 后在进入 responder 前确定性丢弃（`ui_action_dropped_unrequested` 日志），不触发回答校验 fallback；
  - `verify_evidence` 两处 `gate_ui_action` 前再次做显式请求校验，防止旧 checkpoint/其他路径绕过；
- `general_agent` planner addon 不再无条件列 help 卡片，只有本轮 policy 明确请求时允许；
- 显式偏好落库与回答成败解耦：`finalize` 把显式偏好写入移到 `SENT/CLARIFIED/CANCELLED` 外层，`FAILED` 轮次也保存 parser 已通过证据/敏感校验的偏好；focus 仍只在成功/澄清/取消时更新；
- 测试：`test_agent_subgraphs.py` 新增“拉布拉多犬 → planner 幻觉 help_feedback → 丢弃卡片、正常回复、planner 目录不含 help_feedback”和“明确说反馈才下发 help_feedback 且回答通过校验”；`test_profile_memory.py` 新增失败轮次仍保存显式偏好断言；Python 全量 **23/23** 通过；
- 说明：这是确定性 action 适用性门禁，不依赖补 general 示例；没有明确 action 时不再生成卡片或报校验异常，按普通闲聊/咨询回答。

## 4. 下一步（Step 清单）

### Step A · B6 安全止血（10 分钟）
`.gitignore` → `git rm --cached .env .idea` → 首次提交。

### Step B · 向量链路收尾（进度：N1 ✅、N2 ✅、N3 ✅、N5 ✅、N6 ✅）
- ✅ N1 / N2 / N3 / N5 / N6
- 验收：「300 以内跑步耳机」相关且 ≤300；**真零命中**（类目值不存在/过滤落空）能沿阶梯降级出结果；Java 停掉时工具返回明确失败文案；**回表 200 空/null/契约异常能退回 SQL 且不冒充“没找到”**（N3 已于 12-14 满足）。
- 未达成：「故意映射错类目（耳机→服饰）仍能降级出结果」——错类目下 L0 就有 20 条无关结果，零命中触发不会启动（N2 盲区，需置信度门槛 + N4 标定）。

### Step C · 金标集评测 ✅（2026-12-09，口径待 C2 修）
### Step C2 · 评测口径修正（未做，优先于一切调参）
1. `fail_bucket` 混维度：`slot_error` 只在命中时赋值（桶数 > miss 数）→ 拆「命中率 / 槽位准确率」，桶只记 miss；
2. 判分器不认识“正确地说没找到”——`送女朋友的礼物` 按 prompt 回答“该方向暂无合适商品”仍判 `semantic_miss` → 加 `negative_accept`；
3. 语义型金标 `relevant_ids` 用了 `ids("保温杯", pmax=200)` 隐含未沟通约束 → 去掉隐含上限或写进 query；
4. 可复现性：`temperature=0.3`（当前值）不保证稳定；报告需记录阈值/prompt 版本/模型名，每配置跑 3 次取 p50/p95；
5. 目录缺品类而工具 docstring 拿它们当示例 → **12-14 新 seed + prompt v5 已对齐**（40 品类枚举；示例改为 口红/面霜/零食、咖啡豆/茶叶、T恤/牛仔裤；仍缺失的品类返回“暂无”）；旧金标需按新库重写。

**验收**：同配置两轮差异 < 5%；桶数与 miss 数一致；负例有明确通过口径。

### Step D · B3 归属校验 + B5 FAILED 链路（1 天，主要在 Java）
见 §2。验收：A 的 token 读 B 的 conversationId → 403/空；联调失败一轮后下一轮历史看不到兜底文案，模型不学舌。

### Step E · 上下文预算与记忆策略（1–2 天，未做）
- 决策点：Java 存全量 + Python 窗口/摘要（倾向），还是 LangGraph checkpointer；
- 已做：焦点口径（见 §3.2）；
- 验收：连续 10 轮含指代（“那个再便宜点”）不崩、不超 token、第 10 轮仍记得预算约束。

### Step F · 工具面扩展（2 天）
- 已落地 `get_product_detail` / `get_review_summary`（端到端待验）；
- ✅ `get_product_detail` 已于 12-14 完善：HTTP 异常/非 200/契约异常/空 data 分流文案；返回按规格/类别/价格/销量/库存格式化；`product_id` 可留空按焦点补全；拒绝越界 id；缺 user_id 兜底（`scripts/test_product_detail.py` 全绿）；
- `get_review_summary` 仍用 `(resp.json() or {}).get("data") or {}`，非 200 与异常有兜底但未做 `_parse_java_result` 校验（可后续统一）；
- ✅ 12-20 新增 9 个只读客服工具（订单列表/详情、券 mine/available、订单试算、评价原文、购物车、收藏、地址），Java `/internal` 接口按 `UserContext.requireUserId()` 做归属校验并脱敏手机号（详见 §3.8）；写操作已按 §3.15 分级落地：低风险 A 类直写、中风险 B 类聊天内确认后写；表单型与高风险 C 类仍走 UI 交接，写桥接带用户归属/幂等/审计/traceId。

### Step G · SSE 流式（代码 ✅ 2026-12-14；端到端待联调）
- 已做：三端实现与单测/冒烟（见 §3.3）；
- 验证状态：
  - Python：`scripts/test_sse.py`、`scripts/_smoke_sse.py`（200、首帧 187ms、error 帧 1.4s）；
  - Java：`mvnw -Dtest=PythonAgentStreamTest test` 4/4（正常流/上游 500/error 帧/h2c 与 flush 回归）；
  - 前端：`node scripts/test_frontend_sse.cjs` 6 组 + `node --check`；
- 未做：真实环境端到端联调（MySQL/Redis/Python 登录）、首字 < 2s 实测、并发/断线压测；前端需要硬刷新加载新静态资源。

### Step H · 工程化基线（未做）
见 §2 P2。

---

## 5. 需要拍板的决策

1. **status 契约**（B5）：Python `SENT/FAILED` + 失败原因，Java 据此落库；`PENDING_HUMAN` 是否删除。
2. **记忆放哪**（Step E）：Java 全量 + Python 窗口/摘要（推荐）vs checkpointer。
3. **ngram 全文**：按此前共识暂缓，C2 后仍失败的语义词再考虑。
4. **拦截器注释掉的归属比对**：启用（配合 B3）还是删除。
5. **评测指标拆分**：命中 / 槽位 / 延迟三分，桶只记 miss（C2）。
6. **阈值标定**：等 C2 修完，结合 p50/p95 与负例一起定 L0/L2；不再凭感觉改。
7. **B8 上下文数据新鲜度 / 旧脏历史**：历史展示数据是否设 TTL、是否对价格回表校验；`known_products` 当前把旧回复也视为可信来源。

---

## 6. 验收口径（对应接入指引第 7 节）

- [x] 新会话第一条消息 → 有 AI 回复（B2 已修，端到端跑通）
- [x] 上下文服务失败 → 不阻断对话，降级告警（运行证据待补一次）
- [x] 说“300 以内” → 返回商品全部 ≤ 300
- [x] 说“耳机” → 返回相关商品而非销量前 5
- [x] 真零命中 → L1 去类目降级有结果（⚠️ 错映射盲区见 N2）
- [x] 回表 200 但空/null/契约异常 → 退回 SQL，不把空壳给模型；无结果与上游异常文案分开（N3，2026-12-14）
- [ ] 改别人的 conversationId → 读不到（B3）
- [ ] 失败兜底不进历史、模型不学舌（B5）
- [ ] 第 10 轮“那个再便宜点” → 指代补全（Step E）
- [ ] 首字 < 2s 逐字渲染（SSE 三端代码就绪，真实环境待联调）
- [x] 金标 Top5 ≥ 70%（90% / 85%，**口径待修**）
- [ ] 评测可复现：同配置两轮差异 < 5%，桶数与 miss 数一致（C2）
- [ ] 无 `.env` 入库、依赖锁版本（B6 仍是 P0）
- [ ] SSE 端到端：逐字输出、工具调用提示“正在检索商品…”、断线/刷新历史一致
- [ ] 抽象需求 / 重复提问：上下文可溯源回答不被误拦；未知 id 仍拦截
- [ ] 订单/售后客服流式链路：连真实 Java 后查订单/查券/试算/评价原文/购物车/收藏/地址返回与手机号脱敏符合契约（Python 单测已绿，真实端到端待联调）

---

## 7. 明确不做（这一轮）

- （已过时，2026-12-19 更新）多 Agent `graph1` 已实现并接管流式路径；按用户本轮要求**不改 `app/routes/chat.py`/旧 `app/graph.py`**，同步 `/agent/chat` 暂保持单 Agent，待流式回归后再迁移/清理；
- 不做前端商品卡片（等检索质量验收后再评估）；
- 高风险 Tier C（支付/下单/确认收货/秒杀）不开放 Agent 写接口，最终确认仍在业务界面；表单型操作保持业务界面表单；Java 业务写仅通过 §3.15 白名单写桥接（带幂等/归属/业务校验/审计），不扩展其他 CRUD；
- Python 不直连 MySQL/Redis（只有焦点用 Redis，符合接入指引）；
- 增量同步 / 事件驱动建库不做，手动全量重建够用；
- 不引入 `AsyncMilvusClient`（实验性；等外置 Milvus 再评估）。

---

## 8. 关键文件与测试索引

**Python**
- 入口/编排：`app/main.py`、`app/routes/chat.py`、`app/routes/stream.py`、`app/graph.py`、`app/llm.py`、`app/prompts/system.py`（parser_v8/planner_v8/responder_v10）、`app/turn_budget.py`
- 工具/检索：`app/tools.py`、`app/search_ladder.py`、`app/milvus.py`、`app/create_product_milvus.py`
- 焦点/历史：`app/save_focus.py`（known_products/ungrounded_claims/fabrication_problems/CAS）、`app/focus_middleware.py`、`app/get_history.py`、`app/prompts/blocks.py`
- 多 Agent graph1：`app/graph1/state.py`（TypedDict State，含 `approval`、`write_result`、路由结果字段）、`intent.py` / `plan.py`（Pydantic 结构化 schema）、`agents.py`（Agent 注册表/权限/prompt/示例）、`intent_rules.yaml` / `router.py`（三层意图路由）、`node.py`（prepare/parser/planner/approval_prompt/approval_wait/verify_evidence/action_approval_prompt/action_approval_wait/write_executor/responder/verify_answer/clarify/fallback/finalize + 条件路由 + 只读工具注册/客服 evidence 解析 + Agent 权限校验）、`graph.py`（StateGraph 装配，`compile(checkpointer=...)`，可选 router 节点）、`runtime.py`、`ui_action_registry.py`/`ui_action_gates.py`/`ui_actions.py`/`ui_action_writes.py`（UI 卡片注册表 + 分级写执行）、`failure_code.py`；角色 prompt 暂存 `app/prompts/system.py`（PARSER_PROMPT/PLANNER_PROMPT/RESPONDER_PROMPT，parser_v8/planner_v8/responder_v10）
- 订单/客服只读工具（2026-12-20）：`app/tools.py` 新增 9 个只读工具 + `_parse_java_json_result` 结构化解析；Java `Agent/AgentService/InternalQueryService.java`、`InternalController.java` 新 `/internal` 只读接口、脱敏 VO（`OrderListItemVO/OrderDetailVO/MaskedAddressVO/OrderPreviewVO` 等）、`Utils/PhoneMaskUtil.java`；见 §3.8
- Checkpoint 基础设施：ENV `CHECKPOINT_DB_URL`（独立 Postgres DSN）/`CHECKPOINT_POOL_SIZE`/`APPROVAL_REQUIRED_TOOLS`/`APP_ENV`；本地开发用 `data/pg_checkpoint`（127.0.0.1:55432 / `agent_checkpoints`，`initdb -A trust`，仅本地）；安装依赖 `langgraph-checkpoint-postgres`、`psycopg[binary]`（requirements.txt 已加）；Windows 下需 SelectorEventLoop（`python app/main.py` reload 或 `uvicorn ... --reload/--workers>1`），runtime 启动时检测 Proactor 并报明确错误
- 测试（21 个 `scripts/test_*.py` 全部通过）：`scripts/test_search_ladder.py`、`scripts/test_focus.py`、`scripts/test_fabrication_guard.py`、`scripts/test_n3_reback.py`、`scripts/test_product_detail.py`、`scripts/test_prompt_catalog.py`、`scripts/test_budget_timeout.py`、`scripts/test_create_milvus.py`、`scripts/test_sse.py`、`scripts/test_failure_code.py`、`scripts/test_graph1.py`、`scripts/test_service_tools.py`、`scripts/test_graph1_postgres.py`（真实 Postgres 集成，未设置 `CHECKPOINT_DB_URL` 时 SKIP；本机 `.env` 已设 DSN，需先启动 55432 集群）、`scripts/test_after_sale_policy.py`、`scripts/test_observability.py`、`scripts/test_policy_governance.py`、`scripts/test_ui_actions.py`、`scripts/test_ui_action_registry.py`、`scripts/test_ui_action_writes.py`（Tier A/B 写执行、确认卡片、SSE approval 协议）、`scripts/test_profile_memory.py`（画像/会话约束/显式偏好）、`scripts/test_semantic_memory.py`（Milvus 语义记忆层）、`scripts/_probe_ladder.py`、`scripts/_smoke_sse.py`、`scripts/test1.py`、`scripts/eval.py`

**Java**（`C:\SalesWithAgent\SalesWIthAgent`）
- SSE：`Agent/PythonAgentStream.java`、`Controller/SupportController.java`（stream 端点）、`Service/SupportService.java` + `Impl/SupportServiceImpl.java`、`Config/WebMvcConfig.java`（async 330s）、`src/main/resources/spring.properties`（flush）
- 同步桥：`Agent/PythonAgentReply.java`、`Interceptor/PythonAgentInterceptor.java`、`Repository/SupportRepository.java`
- 测试：`src/test/java/.../Agent/PythonAgentStreamTest.java`（7 组，含 approval/approval_resolution 持久化）、`.../Agent/InternalWriteServiceIntegrationTest.java`（6 组，写桥接幂等/归属/业务校验）、`.../SupportRepositoryExtraIntegrationTest.java`（3 组，extra ui_action/approval 持久化）；Java 全量 67/67 通过

**前端**（`src/main/resources/static`）
- `js/api.js`（`streamSupportMessage`）、`js/components/SupportView.js`（事件驱动）、`css/pages.css`（流式光标）
- 自检：`C:\agent-service\scripts\test_frontend_sse.cjs`

---

## 9. 变更记录（关键节点）

| 日期 | 变更 | 验证 |
|---|---|---|
| 12-03/04 | B2/B1 修复；M3/M4 端到端跑通；向量库全量建成 | 运行验证 |
| 12-05 | 在线向量召回接入；上下文降级状态机 | 代码+运行 |
| 12-06/07 | B7 修复；评价/详情工具落地；focus=None 修复、焦点 key 按会话 | 单测 |
| 12-08 | 工具健壮性（异常兜底、user_id 缺失话术）；tool_miss 诊断 | 脚本实测 |
| 12-09 | N1/N2/N6；金标评测两轮（90/85）；focus 改口径（可见 id + CAS）；环境 ACL 修复 | 测试+探针+实测 |
| 12-10 | B8 初版守卫 + prompt v2；`test1.py` A/B → N7/N8 | 测试+实验 |
| 12-14 | **SSE 三端**：Python `/agent/chat/stream`；Java `PythonAgentStream` + `/api/support/.../messages/stream`；前端事件渲染；修 Java→Python 422（HTTP/1.1 h2c）、修 Spring MVC 不 flush（`spring.properties`） | Python/Java 单测+HTTP 冒烟+前端 Node 自检 |
| 12-14 | **B8 改溯源判定 + prompt v3**：known_products（工具∪焦点∪历史宽松格式）/ ungrounded_claims / fabrication_problems；同步仅 ungrounded 硬失败，流式 reset reason=ungrounded_claims；日志打印 problems | `test_fabrication_guard.py`、`test_sse.py` 等全绿 |
| 12-14 | 文档重排：现状/未闭环/已完成/下一步/索引分节，清理过期条目（旧“不要先上流式”、旧测试组数、旧 temperature 值等） | 本文件 |
| 12-14 | **N3 回表校验**：`tools.py::_parse_java_result` 校验 HTTP/JSON/code/data 类型；回表 200 空 data（空串/空白）、null、契约异常、httpx 异常统一退回 SQL 兜底；SQL 兜底也校验，区分「没找到」`没有找到符合条件的商品。`与上游异常 `商品搜索失败（HTTP x）` / `商品搜索失败（上游返回异常）`；日志打 reason/body | `scripts/test_n3_reback.py` 全绿；`test_sse/test_focus/test_fabrication_guard/test_search_ladder` 回归全绿 |
| 12-14 | **完善 `get_product_detail`**：`product_id` 改为可选（按焦点补全/多款反问/拒绝越界 id，与 review 一致）；补 HTTP 异常、非 200、契约异常（`_parse_java_result`）、空 data、缺 user_id 的分流文案；新增 `_format_product_detail` 把 Java 详情行解析为规格/类别/价格/销量/库存，形态不符原样返回 | `scripts/test_product_detail.py` 全绿；N3/SSE/守卫/focus/ladder 回归全绿 |
| 12-14 | **按新 seed 对齐 prompt**：`products_seed_2000.sql`（2000 条/40 品类/商品名唯一）；`tools.py` category 枚举扩为 40 个真实品类、Field 说明与 docstring 示例改为现有品类（口红/面霜/零食、咖啡豆/茶叶、T恤/牛仔裤）；`system.py` 升 **v4**（综合百货/品类枚举/数据来源/示例区间）、`graph.py` 切 v4；`blocks.py` focus 规则对齐引用已展示商品口径；`save_focus.py` 注释示例更新 | `scripts/test_prompt_catalog.py` 全绿；`test_product_detail/test_n3_reback/test_sse/test_fabrication_guard/test_focus/test_search_ladder` 回归全绿；**Milvus/MySQL/金标待重建重跑** |
| 12-14 | **修「跳绳」类枚举外 category 报错 + SSE 喷工具输出**：`SearchProductsInput` 增加 `field_validator` 把枚举外 category 归一化为 None（schema 仍保留 40 枚举给模型），函数体做直接调用防御；`system.py` 升 **v5** 明确禁止传枚举外 category、缺失品类如实说暂无；`stream.py` 的 messages 模式只转发 `AIMessage`/`AIMessageChunk`，过滤 `ToolMessage`（工具结果/工具报错不再进入 token） | `test_prompt_catalog.py` 新增未知 category 归一化用例；`test_sse.py` 新增 ToolMessage 不进入 token 用例；全部测试回归绿 |
| 12-14 | **B4 超时与整轮预算**：`llm.py` 加 `timeout=LLM_TIMEOUT_S(20s)/max_retries=1`；`tools.py` embedding 加 `timeout=10s/max_retries=1`；新增 `turn_budget.py`（`TURN_BUDGET_S=45s`、deadline/remaining/is_timeout_error）；同步 `chat.py` 用 `asyncio.wait_for(remaining)` 覆盖首轮+重试，超时/上游异常统一返回 FAILED 文案不 500；流式 `stream.py` 整轮预算从请求进入起算、等待上限取 `min(心跳, 剩余)`、超时发 error 帧并取消 pump | `scripts/test_budget_timeout.py` 全绿；全部回归全绿 |
| 12-14 | **N5 建库脚本卫生**：重写 `create_product_milvus.py`（删无关依赖/print、分页与 15 类契约校验、0 条拒绝重建、name+category+**spec** 文本修正、向量条数/维度/NaN 校验、暂存集合+row_count+换名切换+失败回滚/中断恢复）；删除残留 `app/test.py`、`app/node.py` | `scripts/test_create_milvus.py` 全绿 |
| 12-15 | 文档复核更新：口径日期、prompt v5 引用、向量库缺口（去掉已完成项并补 N5 能力说明）、Step C2 示例措辞、文件索引补 `turn_budget.py`；清理遗留旧演示库 `app/milvus_demo.db/` | 本文件；`git status` 复核：仍无 `.gitignore`、`.env` 仍为 `AM`（B6 未修） |
| 12-15 | 新增 [Agent-能力深度与演进路线.md](./Agent-能力深度与演进路线.md)：按六个浅层维度（决策深度/只读工具面/薄 API 聚合/短期记忆/评估闭环/数据未焕新）给出证据、企业目标、演进路线、路线图与前置拍板项 | 本文件仅新增文档与链接，无代码变更 |
| 12-16 | 在 [Agent-能力深度与演进路线.md](./Agent-能力深度与演进路线.md) 追加 §10：单 Agent→多 Agent 的 StateGraph/状态设计讨论结论（A/B/C 改造层次、state 粒度与拆分判据、本项目状态分层、多 Agent 形态/角色边界/编排与流式约束/角色级评测/演进路线/待拍板项） | 文档更新，无代码变更 |
| 12-16 | **实现 `app/graph1/failure_code.py`**：`FailureCode` 枚举（fabrication / constraint_unsatisfied / empty_result / tool_error / timeout / planner_invalid / parser_invalid / upstream_error / max_rounds / internal_error）、`FALLBACK_MESSAGES` 兜底文案、`VIOLATION_TO_FAILURE_CODE` 映射（支持 `unknown_id:1203` 等带 detail 后缀与 dict violation）、`failure_code_from_violations` 优先级归并、`failure_code_from_exception` 超时识别；新增 `scripts/test_failure_code.py` | `python scripts/test_failure_code.py` 全绿 |
| 12-19 | **Checkpoints + HITL（会话级 thread / 独立 Postgres）**：`State` 新增 `approval`；新增 `make_approval_prompt_node`（planner 后生成待确认动作+问题）与 `approval_wait`（`langgraph.types.interrupt`，恢复时解析“确认/取消”，写回 `HumanMessage`、记录 approved/rejected；取消输出取消 AImessage 终态 `CANCELLED`）；图新增 `planner→approval_prompt→approval_wait→executor/finalize` 边并支持 `compile(checkpointer=...)`；`SIDE_EFFECT_TOOLS` 与 `APPROVAL_REQUIRED_TOOLS` 配置审批策略（当前只读工具默认不触发）；`app/graph1/runtime.py` 改为 lifespan 初始化 `/关闭`：`AsyncPostgresSaver`+`AsyncConnectionPool`（`CHECKPOINT_DB_URL`，`setup()` 建表；无 DSN 本地/测试降级 `InMemorySaver`，`APP_ENV=production` 强制 DSN；Windows Proactor 检测报错），`init_runtime/get_graph/shutdown_runtime`，新增 `thread_config`/`prepare_run`（会话级 `conversation:{conversation_id}`；pending interrupt → `Command(resume=user_message)`，已有 checkpoint → 仅追加新用户消息，新 thread → DB 历史）；`app/main.py` lifespan 接 runtime 初始化/关闭；`stream.py` 改用 `graph_runtime.prepare_run`/`get_graph`，astream 用 checkpoint config，只转发 `AIMessageChunk`（避免节点返回的完整 AIMessage 重复 token），`final_status` 的 `AWAITING/CANCELLED` 按成功回复映射；`requirements.txt` 加 `langgraph-checkpoint-postgres`、`psycopg[binary]`；本地创建独立 Postgres 集群 `data/pg_checkpoint`（127.0.0.1:55432，DB `agent_checkpoints`），`.env` 加 `CHECKPOINT_DB_URL` | `scripts/test_graph1.py` 新增 HITL（确认恢复/取消与模糊回复/会话 thread 新消息准备/真实 BaseChatModel fake token 流/SSE 暂停恢复）全绿；新增 `scripts/test_graph1_postgres.py`（真实 Postgres：建表 + HITL 暂停/确认恢复 + thread 清理 + runtime 生命周期）全绿；`test_sse.py`、`test_budget_timeout.py`、`test_failure_code.py` 回归全绿；Java/chat.py 未改 |
| 12-19 | **graph1 多 Agent 图编译并接入流式（`chat.py` 未改）**：修 `graph1/node.py` 导入（`from app.graph1.state import State`、`typing.get_args`、`app.logging.log`）、`route_after_prepare` 返回 `parser`、parser 节点移除多余参数、planner 走 `_get_focus()` 并对 focus 外 `product_id` 直接拒绝；`graph1/graph.py` 用 `START` 正常组图；新增 `graph1/runtime.py`（parser/planner `with_structured_output(..., method="function_calling")`、responder 普通 `llm`、`focus_store` 走 Redis CAS）；`app/routes/stream.py` 改用 `graph1.runtime.graph`，`astream` 传 `context={focus,turn_id,conversation_id,deadline}`，`messages` 流只转发 `langgraph_node=="responder"` 的 chunk，终态按 `final_status` 映射 `SENT/CLARIFIED→SENT`、`FAILED→reset(若已发 token)+done(FAILED)`，焦点交给 finalize；保留无 `final_status` 的旧 FakeAgent 兼容分支（旧测试/回滚）；虚拟环境 pydantic 修复回 v2（2.14.4）以匹配 langchain-core 1.8.5 | `scripts/test_graph1.py` 新增（正常检索/parser/planner 失败/编造兜底/约束重规划一次后兜底/空计划/非法消息/focus 透传/流式终态）全绿；`test_sse.py`、`test_budget_timeout.py`、`test_failure_code.py`、`test_fabrication_guard.py`、`test_focus.py`、`test_prompt_catalog.py` 回归全绿；Java 未动 |
| 12-20 | **订单/售后客服只读工具（Python 侧）**：`app/tools.py` 新增 `_parse_java_json_result` + 9 个只读工具（`list_my_orders/get_order_detail/preview_order/get_my_coupons/list_available_coupons/get_product_reviews/get_cart/list_favorites/list_addresses`，JSON 结果包）；`intent.py` goal 与 `plan.py` ToolName 扩展；`node.py` 注册 12 工具、planner payload 补 `recent_dialogue/focus_products`、按工具 schema 归一化/拒绝焦点外 id、JSON→结构化 evidence（orders/order_detail/coupons/coupon_templates/order_preview/review_excerpts/cart/favorites/addresses/not_found/rejected）、空列表/业务拒绝算合法证据、客服目标 TOOL_ERROR 目标感知兜底、`check_answer` 对客服目标/证据跳过商品价目守卫；`failure_code.py` 新增 `SERVICE_GOALS`/`SERVICE_TOOL_ERROR_MESSAGE`；prompt 升 parser_v2/planner_v2/responder_v2；`save_focus.DETAIL_TOOLS` 加 `get_product_reviews`。Java 侧由用户实现 `/internal` 只读接口、`InternalQueryService`、脱敏 VO、`PhoneMaskUtil`、`PythonAgentInterceptor` 鉴权通过后写 `UserContext` | 新增 `scripts/test_service_tools.py` 全绿；既有 Python 自检回归绿（`test_graph1_postgres.py` 因本机 55432 Postgres 未启动失败，环境依赖）；真实 Java 端到端待联调 |
| 12-20 | **Java 售后 v1 + 前端售后页面**：Java 新增售后表/仓储/服务/用户端与管理端接口/Agent 只读接口，规则（待发货/待收货无时限仅退款、已完成 7×24h 内仅退款/退货退款、规则未命中 40012 文案）、模拟退款、幂等与状态机、取消订单互斥、库存/销量/优惠券副作用、订单明细 `orderItemId`；前端新增订单详情申请售后弹窗与售后记录、`我的售后` 面板（筛选/取消/填退货物流）、`api.js` 映射与接口、路由/导航/样式；集成测试 9/9 + compile + 接口映射/静态资源冒烟通过（详见该仓文档第十六节与本文件 §3.9） | `AfterSaleServiceIntegrationTest` 全绿；`mvnw compile` 通过；`/api/aftersales`、`/api/admin/aftersales` 无凭证 401；JS `node --check` 通过；浏览器登录态联调待 Redis 环境 |
| 12-20 | **售后政策规则引擎 + 政策 RAG + 两个工具（Python 侧）**：新增 `app/policies/after_sale_policy.yaml`（10 条规则 + 默认兜底，版本 2026-12-20.1）、`app/after_sale_rules.py`（Pydantic 规则 schema、三值逻辑条件求值、priority 首命、缺事实 need_info、生效窗口、get_policy mtime 缓存）、`app/policy_rag.py`（条款文档渲染、建库行校验、policy_version 过滤检索）、`app/create_policy_milvus.py`（显式 schema 暂存/备份切换建库）、`app/embedding.py`（公共 embedding 工厂）；`tools.py` 新增 `search_after_sale_policy` / `precheck_after_sale` 两个只读工具与输入 schema；`plan.py`/`node.py` 注册两工具、新增 evidence kinds `after_sale_policy`/`after_sale_precheck`、after_sale 改为必须用工具（从 NO_TOOL 移到 TOOL_REQUIRED）；prompt 升 parser_v3/planner_v3/responder_v3；`milvus.py` 同时 load products/policies；`requirements.txt` 加 pyyaml | 新增 `scripts/test_after_sale_policy.py` 全绿（含真实 Milvus Lite 临时库建库/检索/二次重建）；全部既有 Python 自检（除环境依赖 `test_graph1_postgres`）回归绿；本机无 DASHSCOPE_API_KEY，真实政策索引尚未建库（需配置后运行 `python -m app.create_policy_milvus`） |
| 12-21 | **订单情况随售后更新（Java+前端+Agent 同步）**：用户确认保留履约状态 + 增加售后摘要字段。Java `OrdersVO/OrderListItemVO/OrderDetailVO` 新增 `afterSaleStatus/afterSaleStatusText/afterSaleType/afterSaleTicketNo/afterSaleActive`；`AfterSaleRepository.findLatestRelevantByOrderNos`（进行中优先 > 最近 COMPLETED，拒绝/取消不进摘要）；`OrdersRepository.fillAfterSaleSummaries` 在详情/列表统一补齐；`cancelOrders/shipOrders/receiveOrders` 对进行中售后统一 40017；前端 `OrderPanel` 显示售后标签并隐藏冲突操作、`OrderDetail` 显示售后标签并读取 `afterSaleActive`；Agent `/internal/orders*` 同步字段，Python prompt 升 `responder_v5` 要求如实转述售后状态且不暴露字段名。Java 测试 12/12（全量 17/17）、Python 测试全绿 | `AfterSaleServiceIntegrationTest` 通过；`mvnw test` 通过；`node --check` 通过；`scripts/test_after_sale_policy.py` 通过 |
| 12-21 | **启动故障修复（环境）**：FastAPI 启动在 `graph_runtime.init_runtime` 报 `psycopg_pool.PoolTimeout after 10 sec`；定位为本地 checkpoint Postgres 集群 `data/pg_checkpoint` 进程在会话中断后停止（数据目录完整、55432 无监听）。已重新启动本地集群（127.0.0.1:55432）；验证 `scripts/test_graph1_postgres.py` 全绿、FastAPI lifespan 启动/关闭成功；未改业务代码。 | `test_graph1_postgres.py` 通过；lifespan 启动日志 `graph1 runtime initialized` + `milvus preloaded` |
| 12-21 | **售后政策回归金标集（Policy Regression）**：新增 `app/policies/eval/after_sale_policy_cases.yaml`（24 cases，11 类：待发货/待收货各类型、已完成 167/168/168.1h 边界、时区解释、缺签收时间、秒杀、换货、待支付/已取消、AS-003 进行中售后、缺 status→need_info、旧版 2026-12-20.1 版本切换、未生效/过期窗口）、历史归档快照 `app/policies/archive/after_sale_policy_2026-12-20.1.yaml`、过期窗口夹具 `app/policies/eval/fixtures/after_sale_policy_window_expired_fixture.yaml`、评测器 `app/after_sale_policy_eval.py`（Pydantic 金标 schema、路径越界保护、政策缓存、字段比较、分类汇总）、CLI `scripts/eval_after_sale_policy.py`（`--verbose`/`--json-report`，退出码 0/1/2 可接 CI）；Java `AfterSaleServiceIntegrationTest` 新增 `completedOrderMultiplePartialReturnRefundsRespectCumulativeQuantity` 覆盖多次部分退货与累计数量（2 件分两次退完，第三笔 40016）；测试增加金标 24/24 通过、篡改期望可失败、越界拒绝 | `scripts/eval_after_sale_policy.py` 24/24 PASS；`scripts/test_after_sale_policy.py` 全绿；Java `AfterSaleServiceIntegrationTest` 13/13、Java 全量测试套件 22/22 通过（含既有秒杀/流式/上下文测试） |
| 12-21 | **售后进度查询工具 + AS-003 进行中售后预检**：`tools.py` 新增只读 `list_my_after_sales(status?, order_no?, page, size)`（调用 `/internal/aftersales`，支持状态枚举/中文别名、分页与订单号过滤）与 `get_after_sale_detail(ticket_no)`（调用 `/internal/aftersales/{ticketNo}`）；`_parse_java_json_result` 新增 `AFTER_SALE_NOT_FOUND_CODE=40013` → `not_found`；`plan.py`/`node.py` 注册两工具、新增 evidence kinds `after_sales`/`after_sale_detail`、规划校验两分支；prompt 升 `planner_v4`/`responder_v6`（有 AS 售后单号查详情、无单号查列表，枚举中文转述、禁止代操作/承诺到账）；`after_sale_rules.py` 的 `build_facts` 增加 `order.after_sale_active`（读 Java `afterSaleActive`），政策文件升 `policy_version: 2026-12-21.1` 并新增 `AS-003`（已有进行中售后 → ineligible，“该订单已有进行中的售后申请，暂不能重复申请。”）；Java `application.yaml`/`AfterSaleServiceImpl` 默认 policy-version 同步为 `2026-12-21.1`。测试新增四工具/40013/AS-003/规划与图链路断言 | `scripts/test_after_sale_policy.py` 全绿；Python 全量测试绿；Java 测试全绿（售后摘要与 policy version 变更） |
| 12-21 | **用户补充信息文案修正**：`app/after_sale_rules.py` 新增 `FACT_LABELS`/`describe_missing_facts`，`need_info` 的 `message` 与 `missing_info` 只输出中文信息项（内部 `missing_fields` 保留审计）；`tools.precheck_after_sale` 工具结果移除 `missing_fields`、仅返回 `missing_info`；`node.py` evidence 改为 `missing_info`，`build_clarify_text` 新增 `CLARIFY_SLOT_LABELS`/`describe_missing_slots` 翻译槽位（`reference`/`order_no`/`after_sale_type`/`budget` 等不再直接展示），歧义候选改用“序号. 名称”不再输出 `id=`；prompt 升 `parser_v4`/`responder_v4`，明确要求补充信息必须用自然中文并禁止输出后端字段名/代码名。更新 `scripts/test_after_sale_policy.py` 增加用户补充信息表达用例 | `scripts/test_after_sale_policy.py` 全绿；全部 `scripts/test_*.py` 回归绿（含真实 `test_graph1_postgres.py`） |
| 12-22 | **P0-① 售后回答硬校验**：新增 `app/graph1/after_sale_answer_guard.py` 并在 `node.check_answer` 接入（service_mode 跳过商品编造守卫也执行）：禁止后端字段名/代码名、禁止未发生动作/承诺、预检 eligible/ineligible/need_info 决策矛盾检查、need_info 必须用 `missing_info` 中文项、预检必须带“仅供参考/实际提交/系统审核”免责声明、规则编号（AS/SK）与售后单号必须来自 evidence、售后状态一致性；新增 `FailureCode.AFTER_SALE_ANSWER_INVALID` + 兜底文案 + 违规映射；更新 `scripts/test_failure_code.py` 与 `test_after_sale_policy.py` 新增 8 类校验与图链路 fallback 用例 | 新增回答硬校验测试全绿；`test_after_sale_policy.py`、`test_failure_code.py` 全绿；全部 Python 自检通过 |
| 12-22 | **P0-② 预检支持商品行/数量/金额（Java 只读预检支撑）**：Java 新增 `POST /internal/aftersales/precheck`（只读事务，不锁单/不写库）、`AfterSalePrecheckDTO/ItemDTO/VO/ItemVO`，`apply` 与 `precheck` 共用 `evaluateItems/calculateItems`；返回订单事实 + 商品行可退明细/本次校验/金额/最大可退金额/整单要求；支持 `productId(+spec)` 解析订单行，不传 items 时整单类订单自动整单试算；Java 新增 4 个集成测试（部分/累计/越权）；Python `tools.PrecheckAfterSaleInput` 增 `items` 与 `PrecheckAfterSaleItemInput`，调用预检支撑，订单级 eligible+itemsValid=false 覆盖为 ineligible/AFTER_SALE_ITEM_INVALID；`node._service_evidence` 透传；prompt 升 planner_v5/responder_v7；政策升 `2026-12-21.2`（12 条规则：秒杀对齐 Java 已支付整单仅退款、SK-001/SK-002、AS-003 优先级调整、AS-101/102/201/202/204/301/302 覆盖秒杀）；Java/ Python 测试同步 | Java `AfterSaleServiceIntegrationTest` 17/17、`mvnw test` 全量 36/36 通过；Python `test_after_sale_policy.py` 28/28 回归 + 工具/图链路/回答硬校验通过；全量 Python 自检通过 |
| 12-22 | **P0-③ 政策 RAG 真实索引 + 健康检查 + E2E**：`policy_rag.policy_index_status` + `app/main.py` 启动健康日志 + `GET /health/policy-index`；真实建库 `python -m app.create_policy_milvus` 写入 `data/milvus.db` 的 `policies`（`2026-12-21.2`，13 条 chunk）；停止原 Python 服务释放 Milvus 锁后重建并用 `python -m app.main` 重启；真实政策问答（SSE）返回 `2026-12-21.2` 条款；真实订单 `SG20261214191658787145` 预检（用户 8）返回 AS-201/整单仅退款/4088.00 元，直调工具传 `items=[{product_id:2, quantity:1}]` 经 Java 预检返回 40016，Python 覆盖为 ineligible/AFTER_SALE_ITEM_INVALID；`/health/policy-index` 返回 `ok=true/rows=13` | E2E 全链路通过（真实 Milvus + embedding + LLM + Java 8080 + Python 8000）；Python 全量测试通过；文档 §3.10/§3.11 更新 |
| 12-22 | **可观测性：指标 + traceId + 告警**：新增 `app/trace_context.py`（ASGI 中间件/ContextVar/日志过滤/`X-Request-Id` 校验）、`app/metrics.py`（预检/RAG/工具/Java 调用/planner 分路/fallback/轮次/政策索引 Prometheus 指标）、`app/alerts.py`（滚动窗口 + 基线与阈值告警）、`app/observability.py`（统一打点门面 + 政策索引健康检查 + 后台告警循环）、`app/routes/observability.py`（`GET /metrics`、`GET /health/alerts`）；`tools.py` 预检/RAG/Java 调用全打点并透传 `X-Request-Id`；`graph1/node.py` planner/executor/fallback/finalize 与 `stream.py`/`chat.py` 路由接入；Java `PythonAgentStream`/`PythonAgentReply` 转发 MDC traceId（`PythonAgentStreamTest` 4/4 包含头断言）；新增 Prometheus 规则 `ops/observability/prometheus/agent_alerts.yml` 与 README；`requirements.txt` 新增 `prometheus-client` | 新增 `scripts/test_observability.py` 全绿；全部 16 个 Python `test_*.py` 通过；Java 全量 49/49 通过；实测 `/metrics`/`/health/alerts`/`/health/policy-index` 200，`X-Request-Id` 响应头回写一致 |
| 12-22 | **政策版本治理：版本同步 + 冲突分析 + CI + 发布归档**：新增 `app/policy_governance.py`（版本同步解析 Java application.yaml/${ENV:default}/@Value、gate、归档、索引构建）、`app/policy_analysis.py`（代表域 + 三值逻辑分析 shadowed/unreachable/overlap/同优先级重叠）；新增脚本 `check_policy_version_sync.py`、`analyze_policy_conflicts.py`、`ci_policy_gate.py`（子进程调用回归 CLI）、`policy_release.py`；`eval_after_sale_policy.py` 支持 `--policy`；两仓新增 `.github/workflows/policy-governance.yml`（版本同步 + 冲突 + 回归 + artifact 上传，配置仓库变量）；新增 `ops/policy/README.md` 发布/灰度/回滚 Runbook；归档 `after_sale_policy_2026-12-21.2.yaml`；当前规则基线 overlap=19 / shadowed=0 / unreachable=0 | 新增 `scripts/test_policy_governance.py` 全绿；`ci_policy_gate.py --java-root` 实测 PASS；`policy_release.py` 实际归档当前版本；全部 Python/Java 测试通过；文档 §3.12 更新 |
| 12-22 | **Agent 写操作 UI 交接（人工最终确认）**：`Plan.ui_action`/`State.ui_action`/`ui_actions.py` 定义 9 类打开业务界面的 action（下单仅当前购物车、取消订单、支付、确认收货、评价、申请售后、取消售后、退货物流、修改地址）；`gate_ui_action` 按只读 evidence 做确定性门禁；`ui_action_answer_guard` 禁止已执行/已打开声称与字段泄漏，新增 `FailureCode.UI_ACTION_ANSWER_INVALID`；prompt 升 planner_v6/responder_v8；`stream.py` 成功 done 携带 action；前端 `SupportView` 操作卡片 + `Checkout/OrderDetail/AfterSaleForm/AfterSalePanel/AddressPanel` 预置联动（`Store.uiPreset`）；Java `PythonAgentStream` 将 action 持久化到已有 `agent_messages.extra` JSON 列，`MessageVO.extra`/`SupportRepository` 读回，前端历史仍显示卡片 | 新增 `scripts/test_ui_actions.py` 全绿；全部 17 个 Python `test_*.py` 通过；Java 全量 55/55（含新增 stream action 持久化与真实 MySQL extra 集成测试）；Python 8000 真实 LLM SSE 冒烟 5 类 action 均按预期返回；前端 `node --check` 通过；文档 §3.13 更新 |
| 12-22 | **UI 卡片注册表 + 全量 UI 写入口登记**：新增 `app/graph1/ui_action_registry.py`（24 张卡片/23 启用/buy_now 按约定关闭，参数白名单、evidence/tools、卡片文案、frontend handler、forbidden_claims、covers）与 `ui_action_gates.py`（新卡片门禁 + 证据补全）；`ui_actions.py` 收口为门面，`UiActionProposal` 统一 `{action, params}`；planner prompt 的 action 目录由注册表动态生成（删除硬编码清单）；`ui_action_answer_guard.py` 改为注册表驱动；新增 parser_v5 管理页请求放行、planner_v7/responder_v9；纯页面卡片允许 `steps=[]`；前端 `SupportView.js` 改为 `action.card` 文案 + 24 个 handler 注册表，新增优惠券/收藏/购物车/地址增删改默认/再次购买/评价有用/秒杀/举报/反馈等预置联动（Detail/FavoritesView/CartDrawer/CouponPanel/AddressPanel/OrderDetail/CSS） | 新增 `scripts/test_ui_action_registry.py` 全绿；全部 18 个 Python `test_*.py`（含 Postgres）通过；9 个前端 JS `node --check` 通过；Python 8000 真实 LLM SSE 冒烟 seckill_join/help_feedback/favorite_shop_remove 返回注册表卡片；文档 §3.14 更新 |
| 12-22 | **规则元数据化 + Java precheck 权威化 + RAG 发布门禁**：Java 新增 `after-sale/after-sale-rules.json`（12 条规则 + defaults，与 Python 同构）与 `AfterSaleRuleMetadataService`（启动版本校验、三值逻辑、priority 首命；`apply` 与 `precheck` 共用，precheck 新增 decision/reasonCode/matchedRuleId/orderRuleId/message/decisionSource，支持 EXCHANGE，新增 `GET /internal/aftersales/policy-metadata`）；Python `policy_governance.check_rule_metadata_alignment` 逐条对齐元数据并接入 `ci_policy_gate.py`（4 步门禁）；`tools.precheck_after_sale` 所有类型统一调 Java precheck，decision/reason/matched 以 Java 为准，Python 仅补 citation/guidance，旧版无结论字段才回退并标 `decision_source`；Java/Python 政策版本不一致 fail closed；新增 RAG 索引完整性校验 `policy_rag.verify_policy_index`、`create_policy_milvus` 写 `policy_index_receipt.json`（绑定 policy_version + policy_sha256 + rows + rule_ids）、`policy_release.py` 改为门禁→RAG 重建/回执+在线索引校验→归档→`policy_release_manifest.json`，未通过索引校验拒绝发布；Java/Python workflow 补元数据触发路径/跨仓变量缺失 warning 跳过；`ops/policy/README.md` 更新 | `scripts/test_policy_governance.py` 全绿（元数据对齐/篡改失败/回执/发布拦截/manifest）；`scripts/test_after_sale_policy.py` 全绿（28 例回归/RAG verify/Java 结论优先/fallback/版本不一致/EXCHANGE）；`test_service_tools.py`、`test_ui_actions.py` 回归绿；Java 全量 58/58 通过（含 AfterSaleRuleMetadataServiceTest 2 与 precheck exchange 新用例）；真实 RAG 重建/发布与 Java→Python 端到端联调未执行 |
| 12-22 | **分级 Agent 写（Tier A 直写 + Tier B 聊天内确认卡片后写）**：注册表升级 28 action（8 直写/8 确认后写/11 UI 交接/buy_now 关闭），新增 ui_action_writes、graph action_approval_prompt/action_approval_wait/write_executor，SSE approval/approval_resolved，Java InternalWriteService 写桥接 + agent_write_requests 幂等表 + 审批 extra 原地更新，前端确认卡片与 Store 刷新 | 19/19 Python 测试、67/67 Java 测试通过；真实 Python→Java 写桥接冒烟 200；文档 §3.15 更新 |
| 12-22 | **操作卡片完成后只移除卡片、保留 Agent 回复消息（方案 C，覆盖全部卡片）**：新增 DELETE 卡片接口与 `SupportRepository.retireOperationCard/removeApprovalCardMessage`（只清理 extra.ui_action/approval，不删消息；归属校验）；PythonAgentStream 审批完成清理卡片字段；前端 `api.js` 写成功广播、`store.js` 操作映射 + `operationCards` 上下文与后端移除、SupportView 本地清空卡片展示；全部 UI 交接 action 纳入映射 | Java 68/68 通过；Python 19/19 通过；3 个前端 JS `node --check` 通过；文档 §3.16 更新 |
| 12-23 | **用户画像持久化（Java/MySQL 主数据 + 显式偏好/会话约束/行为推断 + Outbox/Kafka，方案 B）**：MySQL 新增 user_profile/entry/evidence/behavior_daily；Java 新增 UserProfileService/Repository/InternalProfileController/ProfileController（GET/DELETE /api/profile 清除）、ProfileEventPublisher、ProfileBehaviorConsumer、Kafka 画像独立 topic/消费者组/DLT；Favorite/Cart/Review 业务事务发行为事件；Python parser_v6 抽取 explicit_preferences（证据校验）、focus constraints 合并注入、stream 读取 Java 画像并注入 planner/responder、finalize 调 Java 内部接口；默认不强制单独同意但提供查看/清除 | Java 76/76、Python 20/20 通过；Kafka 路由单测通过；真实 Kafka broker 与真实 LLM 画像抽取待联调；文档 §3.17 更新 |
| 12-23 | **行为推断事件补齐 + Milvus 语义记忆层落地**：新增售后/领券/地址/购物车改数量行为事件（Favorite/Cart/Review/AfterSale/Coupon/Address 事务内 Outbox），ProfileBehaviorConsumer 统计 after_sale/coupon_claim/address_change/cart_add；新增 user_memory 表 + Java UserMemoryService/Repository/internal memories 接口；Python semantic_memory 后台摘要→Java元数据→Milvus user_memories（1024维/AUTOINDEX/COSINE）→召回后 Java resolve 回表 → planner/responder 注入；清除画像同步清 MySQL+Milvus（Java→Python /internal/profile/memory/clear） | Java 78/78、Python 21/21 通过；临时 Milvus Lite 集合/写入/过滤/删除实测通过；真实 Kafka broker/真实 LLM 摘要待联调；文档 §3.17 更新 |
| 12-23 | **修复“我叫张三/我喜欢养宠物”未进入结构化画像**：DB 排查发现两条只进了 user_memory 语义记忆；原因是属性白名单缺少 name/hobby/pet，parser_v6 只按“偏好”抽取未覆盖姓名；升级 parser_v7 明确姓名/爱好/宠物示例，Python 增加确定性兜底（我叫/叫我→name、喜欢养宠物→hobby、记住+喜欢X→hobby，evidence 逐字原话，替换同证据的 category=pet_supplies 枚举码），Java 白名单增加 name/hobby/interest/pet，name 单值覆盖 | Python 21/21、Java 79/79 通过；新增姓名/宠物抽取单测与 Java 白名单/姓名单值覆盖集成测试；需重启两端服务后复测 |
| 12-23 | **画像属性开放 + 每用户60条容量治理**：去掉固定属性白名单（Agent 动态给 attribute/attribute_label/cardinality，Java 自动登记 user_profile_attribute，无 pending/人工审核，仅敏感黑名单+证据/结构校验，同中文 label 自动归并）；新增 user_profile_open_attributes.sql 并回填 attribute_label；每用户显式+推断合计上限60，超限按贡献度（显式100/推断0+confidence×30+evidence_count×3+近度20/10，同分淘汰最旧）淘汰1/3（20条），写入和推断标签重建后均执行；Python parser_v8 开放属性+敏感黑名单+确定性兜底（pet=养宠物）；渲染改用 Java attributeLabel | Python 21/21、Java 81/81 通过；新增动态属性自动注册/同 label 归并/敏感属性拒绝/60条超限淘汰测试；本机迁移已执行；需重启两端服务后复测 |
| 12-23 | **三层意图路由（阶段一）**：新增 agents.py（6 Agent 独立 prompt/tool/action/examples，15 goal 全覆盖）、intent_rules.yaml（L1 高精度规则）、router.py（L1 规则→L2 Milvus intent_examples topK=8 召回→L3 LLM 仅 topK 候选分类，>0.80 路由否则 clarify；无 embedding 召回直接 clarify）、runtime/main 接入、State/Graph 可选 router 节点、planner 工具/卡片裁剪与越权校验、router 指标；clarify 合成 Intent 走既有 clarify 节点，执行图/写审批/UI 门禁复用 graph1 | Python 22/22 通过（新增 test_intent_router.py，含临时 Milvus Lite 索引实测）；旧单图路径 router=None 兼容；第二阶段（独立子图/上下文/细槽位与工具裁剪）待做；真实 LLM/embedding 端到端待联调；需重启 Python 服务 |
| 12-23 | **三层意图路由第二阶段：Agent 独立子图/独立上下文/细槽位/工具参数裁剪**：新增 agent_slots.py（6 Agent 专属 slots，公共 Intent/画像抽取保留）；AgentConfig 增 tool_args 并按 Agent 裁剪工具参数，校验层硬拒绝越权参数（agent_arg_forbidden）；build_graph(fixed_agent) 独立编译子图、AgentDispatcher 按 conversation:{cid}:agent:{id} 独立 checkpoint thread；每 Agent 独立 parser/planner/responder prompt 与过滤 focus 视图；挂起 HITL 直接 resume 对应 Agent thread；clarify 走无 Agent thread 轻量图；runtime/stream 经 dispatcher 接入，旧 get_graph/FakeAgent 路径兼容 | Python 23/23 通过（新增 test_agent_subgraphs.py）；Java 81/81 不变；跨 Agent 已有 thread 的交接摘要待后续；真实 LLM/Postgres 多 thread HITL 端到端待联调；需重启 Python 服务 |
| 12-23 | **根因修复：L3 增加 business / no_business 路由轴**：个人陈述/闲聊/仅记录不再被强塞 topK 业务候选；AgentRouteResult 新增 route 字段，L3 先判 no_business → 直接 general_agent（不受 topK 限制、不应用 0.80 阈值），business 仍在 topK 内且 >0.80 才路由、否则 clarify；L2 业务候选排除 general_agent；State/RouteDecision/dispatcher context 增加 route_kind；保留无召回/异常直接 clarify；general_agent 公共 parser 仍提取 explicit_preferences | Python 23/23 通过（test_intent_router/test_agent_subgraphs 新增 no_business 用例）；Java 81/81 不变；clarify 路径画像提取前移为独立 profile_extract 节点待后续；需重启 Python 服务 |
| 12-24 | **单仓迁移**：Python 服务整体迁入 Java 仓库 `agent-service/` 子目录（保留 `.docs/`）；移除原独立 `.git`；新增 `agent-service/.gitignore` 与 `.env.example`，`.env` 不再暂存；`app/milvus.py` 的 Milvus URI 改为按文件位置推导；`app/policy_governance.py::resolve_java_root` 增加单仓根候选；`test_policy_governance.py` / `test_ui_action_registry.py` 路径与 workflow 断言改为单仓；`ops/policy/README.md` 与脚本 docstring 的 `--java-root` 改为 `..`；Python 政策 CI 并入根 `.github/workflows/policy-governance.yml`（单仓 checkout、无跨仓变量/Token、触发路径合并、artifact 路径改为 `agent-service/data/policy_*.json`） | `scripts/test_policy_governance.py`、`scripts/test_ui_action_registry.py`、`scripts/check_policy_version_sync.py --java-root ..` 通过；`scripts/ci_policy_gate.py --java-root ..` PASS（版本三处一致、规则 12/12 对齐、政策回归 28/28）；Java 源码未改、未跑 Java 测试；GitHub Actions 首跑待推送后验证 |
| 12-24 | **根因修复：UI action 无明确请求按闲聊处理**：新增 ui_action_requests.py（全部启用 action 显式请求模式，未知 action 拒绝）；planner 只暴露用户明确请求的 action 目录并丢弃未请求 action（记录 ui_action_dropped_unrequested）；verify_evidence 再次兜底；general_agent 不再无条件暴露 help 卡片；显式偏好落库与回答成败解耦（FAILED 也保存 parser 已校验偏好）；修复“我家养有一条拉布拉多犬”触发 help_feedback 幻觉导致 ui_action_answer_invalid / 画像丢失 | Python 23/23 通过（test_agent_subgraphs/test_profile_memory 新增回归）；Java 81/81 不变；需重启 Python 服务；真实 LLM 端到端待联调 |
