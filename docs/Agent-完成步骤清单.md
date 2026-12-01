 # Agent 功能完成步骤清单

> 基于 2026-11-30 的代码现状盘点整理。总体架构与验收标准见 `docs/Agent-落地路线图与操作步骤.md`，接口契约见 `docs/官方客服前端接口契约.md`，本文只回答一个问题：**接下来按什么顺序把 agent 做完**。
>
> 范围说明：只列功能完成步骤，不包含既有 bug 修复。

---

## 一、现状盘点（做到哪了）

### 已实现
| 内容 | 位置 |
|---|---|
| Spring AI 依赖（openai / deepseek starter）+ DashScope 配置（qwen-plus + text-embedding-v3） | `pom.xml`、`src/main/resources/application.yaml` |
| ChatClient Bean + 系统提示词 | `Config/AiConfig.java` |
| 模型连通性验证（ping） | `AgentTest/AgentServiceImpl.java` |
| 导购工具 `searchProducts`（@Tool，槽位参数） | `Agent/LeadingTools.java` |
| 检索抽象接口 + SQL 过滤召回 | `Agent/ProductsRetriever.java`、`Agent/HProductsRetriever.java` |
| AI 回复封装（Reply / replyProvider / AiReply） | `Agent/AiReply.java` 等 |
| 客服会话列表 / 消息列表查询 | `Controller/SupportController.java`、`Repository/SupportRepository.java` |
| 前端客服页 `#/support`：真实调用优先、失败降级演示数据、乐观渲染、幂等键 | `static/js/components/SupportView.js`、`static/js/api.js` |

### 部分实现 / 空壳
| 内容 | 缺口 |
|---|---|
| `POST /api/support/.../messages` 发消息 | `SupportRepository.sendMessage()` 方法体为空；AI 回复不落库；契约要求"POST 只返回 USER 消息，Agent 回复经聊天记录接口返回"，当前直接返回 Reply，不符 |
| `AiReply.reply()` | 忽略 conversationId，无多轮上下文 |
| `HProductsRetriever` | score 是 Random 假打分；embedding 只算不用，向量召回未实现 |
| `ProductSearchService.doSearch()` | 返回 `toString()` 测试格式，不是给模型看的结构化结果 |
| `POST /api/agent/chat` | `Service/Impl/AgentServiceImpl.agentChat()` 返回 `""` |
| `ProductToolRegister` | 空类 |

### 未实现
- 消息落库 + 幂等去重（前端已传 Idempotency-Key，后端没接）
- `agent_tool_calls` 工具调用日志表（无任何代码使用）
- 表结构落地：仓库内无 .sql 文件；`agent_conversations` 代码里用了 `last_message/last_at` 列，路线图 DDL 里没有，需对齐
- `POST /api/support/conversations/{id}/read`、`GET /api/support/contact`
- 商品向量表 + 离线 embedding 任务
- `getProductDetail` / `getUsableCoupons` 工具
- RAG（kb_documents / kb_chunks、DocumentRetriever、引用溯源）
- 售后（规则表、工单表、写工具、人工兜底）
- 统一入口意图路由
- 评测集与降级开关

---

## 二、执行步骤（按顺序做）

### Step 1：把"发消息 → AI 回复 → 落库"闭环打通（最优先）

这是当前离完成最近、也是其他一切步骤的地基。

1. **对齐并落地建表 SQL**（新建 `src/main/resources/sql/` 或 docs 下统一维护）：
   - `agent_conversations`：在路线图 DDL 基础上补 `last_message`、`last_at` 列（与 `SupportRepository` 查询对齐）
   - `agent_messages`：按路线图 DDL，另加幂等去重所需字段（如 `idempotency_key` 唯一索引）
   - `agent_tool_calls`：按路线图 DDL 建好，Step 3 用
2. **实现 `SupportRepository.sendMessage()`**：USER 消息落库、按 Idempotency-Key 去重、更新会话 `last_message/last_at`
3. **改造 `SupportServiceImpl.sendMessage` 流程**，对齐前端契约：
   - POST 同步返回 USER 消息（含幂等命中时返回原消息）
   - 调 `AiReply` 拿到回复后，把 ASSISTANT 消息也落库
   - 前端通过聊天记录接口拿到 Agent 回复（首版纯文本轮询即可，不做 SSE）
4. **验收**：前端 `#/support` 关掉演示降级，发一条消息 → 刷新聊天记录能看到 USER + AGENT 两条；同一幂等键重发只产生一条 USER 消息。

### Step 2：多轮会话记忆

1. `AiReply.reply()` 真正使用 `conversationId`：从 `agent_messages` 加载最近 N 条历史，拼进 prompt（或用 Spring AI ChatMemory + 自定义持久化）
2. 会话不存在 / 不属于当前用户时的处理：userId 一律从 `UserContext` 取，工具与查询内部二次校验归属
3. **验收**：第一轮"我想买跑步耳机"，第二轮"预算 300 以内"，模型能结合上文正确填槽。

### Step 3：工具调用日志

1. 在工具执行处统一包一层：记录 `tool_name / args / result 摘要 / status / cost_ms` 到 `agent_tool_calls`
2. **验收**：触发一次 `searchProducts`，表里有一条完整记录，能据此归因"模型选没选工具、参数对不对"。

### Step 4：导购检索做实（Step 1 场景收尾）

1. **商品向量离线任务**：建商品向量表（productId、embedding、index_version），写可重复执行的 job 读商品 → 调 embedding → 写向量；线上只读
2. **实现向量召回**：`HProductsRetriever` 里把"只算不用"的 query embedding 用起来，SQL 过滤 + 向量两路召回，RRF 融合，替换 Random 假打分；`Candidate.source` 标明来源路
3. **结构化输出**：`ProductSearchService.doSearch()` 返回给模型友好的结构化文本/JSON（名称、价格、卖点、库存），替换 `toString()`
4. **补两个只读工具**：`getProductDetail(productId)`（复用 `ProductsService.getProduct`）、`getUsableCoupons()`（复用 `CouponsService`），注册进 `LeadingTools`；生成层提示词约束"只能引用候选结果字段，不许编价格库存"
5. **评测集**：`docs/eval/product_search_golden.json` 写 50 条，只测检索层，跑出 Recall@10 / MRR / 空结果率基线
6. **降级**：模型超时 / 检索异常时返回友好提示，不 500
7. **验收**：见路线图 Step 1 退出条件（组合调用"这耳机能便宜多少"→ 先搜商品再查券）。

### Step 5：补齐客服配套接口 + 处理 /api/agent/chat

1. `POST /api/support/conversations/{id}/read`（标记已读）
2. `GET /api/support/contact`（`HelpCenter.js` 在用）
3. `POST /api/agent/chat` 二选一：要么实现为独立调试入口（接同一套 AiReply + 会话），要么删掉空壳统一走 `/api/support`。**不要留一个返回空字符串的接口**
4. 清理 `AgentTest`、空的 `ProductToolRegister`（确认无用后删除或赋实）
5. **验收**：前端客服相关页面全部走真实接口，无演示降级提示。

### Step 6：RAG（复用检索抽象）

1. 准备售后政策 / FAQ 文档，按标题段落切块（500~800 字，带 `{source, section, docId}` 元数据），建 `kb_documents`、`kb_chunks`
2. 离线 embedding job（与 Step 4 商品向量同一套管道，带 index_version，query 与文档同模型同版本）
3. `DocumentRetriever` 实现检索接口：关键词 + 向量两路，RRF 融合
4. 注册检索工具，回答强制带 `[来源: xxx §n]` 引用
5. 20 题评测 `{question, expectedDocIds}`，记录命中率 / 引用正确率
6. **验收**：问"退货要几天"能指出具体条款。

### Step 7：售后（唯一写操作，放最后）

1. 状态机规则表写死在代码（待发货可取消 / 待收货可退货 / 已完成 7 天内可售后 / 已取消只能咨询），不交给模型判断
2. 建 `after_sale_tickets` 表（含 `idempotency_key` 唯一索引）
3. 三个工具：`queryOrder`（读，校验归属）、`checkAfterSaleEligibility`（读，查规则表）、`createAfterSaleTicket`（写，带幂等键，**只建工单不改订单状态**）
4. 人工兜底阈值先于模型判断：金额超限 / 30 天内第 N 次 / 敏感词 → 直接转人工（`Reply.status = PENDING_HUMAN` 已有枚举，接上）
5. 所有写操作落 `agent_tool_calls` 审计
6. **验收**：同一 key 提交两次只产生一条工单；非法状态被拒并说明原因。

### Step 8：统一入口（意图路由）

1. 先关键词规则路由（售后 / 导购 / RAG），不足再用模型分类；每次路由记日志
2. 三组工具注册到同一 Agent，按路由结果决定暴露哪一组
3. **验收**："我的订单能退吗"→售后；"有没有便宜耳机"→导购；"退货政策怎么写的"→RAG。

---

## 三、执行纪律（沿用路线图）

1. 每步先 curl 验证后端，前端最后联调
2. 工具先只读，写操作放最后（Step 7）
3. 评测集必须真写出来，改动前后跑数字对比
4. userId 只从 token / UserContext 取，永不信任模型或前端传的 id
5. 密钥只走环境变量（DASHSCOPE_API_KEY），不进仓库

## 四、时间不够时的裁剪

| 可用时间 | 做到哪 |
|---|---|
| 1 周 | Step 1~3（闭环 + 记忆 + 日志），导购用现有 SQL 召回凑合 |
| 2~3 周 | Step 1~5（导购完整 + 评测基线） |
| 4 周+ | 加 Step 6 RAG；售后与路由再往后排 |