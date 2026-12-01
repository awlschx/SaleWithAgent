 # Agent 功能完成步骤清单

> 基于 **2026-12-01** 的代码现状盘点（上一版 2026-11-30）。总体架构与验收标准见 `docs/Agent-落地路线图与操作步骤.md`，接口契约见 `docs/官方客服前端接口契约.md`，本文只回答一个问题：**接下来按什么顺序把 agent 做完**。
>
> 范围说明：只列功能完成步骤，不包含既有 bug 修复；但「二、阻塞项」里那几条会让功能直接失效，必须先处理。
>
> **维护规则：每次改完代码，同步更新本文的「现状盘点」「阻塞项」「Step 状态」三处，保持清单与代码一致。**

---

## 一、现状盘点（做到哪了）

### 已实现（🟢 可用）

| 内容 | 位置 |
|---|---|
| Spring AI 依赖（openai starter 走 DashScope 兼容模式）+ `qwen-plus` / `text-embedding-v3` 配置 | `pom.xml`、`src/main/resources/application.yaml` |
| `ChatClient` Bean（含 defaultSystem）+ `TokenCountEstimator` Bean | `Config/AiConfig.java` |
| **发送消息闭环**：user 落库 → 调模型 → **assistant 落库** → 返回 `{userMessage, reply}` | `Controller/SupportController.java#L38`、`Service/Impl/SupportServiceImpl.java`、`Repository/SupportRepository.java`、`VO/SendMessageVO.java` |
| 会话摘要维护：`last_message` / `last_at` / `message_count` 自增 | `SupportRepository.touchConversation()` |
| 会话列表（offset 分页 + count）、消息列表（游标分页 + 多取一条算 hasMore） | `SupportRepository.getConversations()` / `getMessages()` |
| 导购工具 `searchProducts`（@Tool + 4 个槽位参数，描述里明确"没提到就留空，不要猜"） | `Agent/LeadingTools.java` |
| 检索抽象接口 + SQL 过滤通道（只用 products 真实列；白名单排序；`stock > 0`；按名次给确定性分数，`source="sql"`） | `Agent/ProductsRetriever.java`、`Agent/HProductsRetriever.java` |
| 检索编排：召回 → 取前 5 → `id IN (:ids)` 回表 → 拼成模型可读文本；空结果与异常都有兜底 | `Agent/AgentService/ProductSearchService.java` |
| AI 回复封装（`Reply` / `replyProvider` 接口 / `AiReply` 实现，AI 失败落兜底文案不抛 500） | `Agent/AiReply.java`、`Agent/replyProvider.java`、`Agent/Reply.java`、`Common/ReplyStatus.java` |
| 前端客服页：真实接口优先、404/405 降级演示、乐观渲染、幂等键、**消费 `{userMessage, reply}` 直接追加 AI 气泡** | `static/js/components/SupportView.js`、`static/js/api.js` |
| 三张表已在库（`agent_conversations` / `agent_messages` / `agent_tool_calls`） | MySQL（仓库内无 `.sql` 文件） |
| Git：`branch1` 已合并进 `master` 并删除，远程只剩 `master` | — |

### 🟡 部分实现 / 空壳

| 内容 | 缺口 |
|---|---|
| 向量通道（**由你本人实现**） | `HProductsRetriever` 已注入 `EmbeddingModel` 并留好扩展位（打分循环是接入点）；待补：query 向量化、候选集内余弦、与 SQL 名次分融合、`source` 标 `vector` / `hybrid` |
| `AiReply.reply()` | 忽略 `conversationId`，**无多轮上下文**；注入的 `supportRepository` 未使用 |
| 幂等 | 前端已发 `Idempotency-Key`，Controller **未接收**；`agent_messages` 无 `client_message_id` 列，重试会重复插入 |
| `POST /api/agent/chat` | `Service/Impl/AgentServiceImpl.agentChat()` 仍返回 `""` |
| `ProductToolRegister` | 空类、无 `@Component`、无任何引用 |

### 🔴 未实现

- 幂等去重（`client_message_id` 列 + 唯一索引 + 先查后插 + 唯一键冲突兜底）
- `agent_tool_calls` 工具调用日志（建了表，**零代码使用**）
- `POST /api/support/conversations/{id}/read`（标记已读）
- `GET /api/support/contact`（`HelpCenter.js` 在用）
- 商品向量表 + 离线 embedding 任务
- 多轮上下文组装（按 token 预算裁剪最近 N 条）
- `getProductDetail` / `getUsableCoupons` 工具
- RAG（`kb_documents` / `kb_chunks`、`DocumentRetriever`、引用溯源）
- 售后（规则表、工单表、写工具、人工兜底）
- 统一入口意图路由
- 评测集、降级开关、可观测（工具耗时 / 失败率 / token 成本落库）

---

## 二、🧱 阻塞项（修完才能验收功能）

| # | 问题 | 状态 |
|---|---|---|
| B1 | `HProductsRetriever` 用了 `price_max` / `brand` / `color` 列（products 表没有） | ✅ 已修（2026-12-01）：价格统一用 `price`，删掉 `brand` / `color` 分支 |
| B2 | `order by :orderBy desc` 把参数当列名 | ✅ 已修：`SORT_COLUMN` 白名单拼列名（价格→price、销量→sales）+ `, id desc` |
| B3 | `doSearch()` 返回 `toString()` | ✅ 已修：返回 `id｜名称｜价格｜库存` 每行一条，带召回条数说明 |
| B4 | 缺 `client_message_id` | ⬜ 待做：`ALTER TABLE agent_messages ADD COLUMN ... + UNIQUE(conversation_id, client_message_id)` |

---

## 三、执行步骤（按顺序做）

### Step 1 ✅ 发消息 → AI 回复 → 落库闭环（2026-12-01 完成）

已完成，验收记录：

| 验收项 | 结果 |
|---|---|
| 发一条消息，`agent_messages` 多两条（user + assistant） | ✅ |
| 接口返回 `{ userMessage, reply }`，两条都带真实 id 与时间 | ✅ |
| 前端发完立刻看到右侧自己、左侧 AI 回复，无需再拉列表 | ✅ |
| AI 调用失败时返回兜底文案而不是 500 | ✅ |
| 会话 `last_message` / `last_at` / `message_count` 同步更新 | ✅ |

```bash
curl -X POST "http://localhost:8080/api/support/conversations/1/messages" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"clientMessageId":"t-1","contentType":"TEXT","content":"我的订单能退吗"}'
```

---

### Step 2：幂等去重（半小时，防重复扣费）

1. 建表变更：

```sql
ALTER TABLE agent_messages
  ADD COLUMN client_message_id VARCHAR(64) NULL COMMENT '前端消息唯一标识',
  ADD UNIQUE KEY uk_client (conversation_id, client_message_id);
```

2. `SupportController.sendMessage` 接 `Idempotency-Key` 头（与 body 里的 `clientMessageId` 二选一）；
3. `SupportServiceImpl.sendMessage` **调模型之前**先查：命中直接返回已有 `userMessage` + 之前那条 `reply`；
4. `insertMessage` 写入 `client_message_id`；`DuplicateKeyException` 兜底回查；
5. **验收**：同一 key 连发两次 → `agent_messages` 只有一条 user，且**模型只被调用一次**（日志可证）。

---

### Step 3：多轮会话记忆

1. `AiReply.reply(conversationId, userMessage)` 真正使用 `conversationId`：查最近 N 条（`role in ('user','assistant')`）按 `token_count` 预算裁剪，拼进 prompt；
2. 会话归属校验：`agent_conversations.user_id = UserContext.getUserId()`，不匹配直接拒绝；
3. **验收**：第一轮"我想买跑步耳机"，第二轮"预算 300 以内"，模型能结合上文补全槽位（日志里 `slot` 的 category/priceMax 正确）。

---

### Step 4：工具调用日志

1. 用 `@Aspect` 切 `@Tool` 方法（或统一包一层执行器），把 `tool_name / args / result 摘要 / status / cost_ms / conversation_id` 写进 `agent_tool_calls`；
2. 失败也要落一条（`status=FAILED` + 异常信息），便于归因；
3. **验收**：触发一次 `searchProducts`，表里有一行完整记录；改一次工具报错，能看到 `FAILED` 记录。

---

### Step 5：导购检索做实（B1~B3 已修，剩向量与工具）

1. ~~修阻塞项 B1/B2/B3~~ ✅ 2026-12-01：真实列名、白名单排序、可读输出都已完成；
2. **向量通道（你本人实现）**：`HProductsRetriever` 里用已注入的 `embeddingModel` 做 query 向量化，在 SQL 候选集内算余弦，替换掉按名次给的临时分，`source` 标 `vector`；
3. **商品向量来源**：新建 `product_vectors(product_id, vec, dim, model_version, updated_at)`，写可重复执行的离线 job（读在架商品 → 拼文本 → embed → 落库），启动加载进内存；
4. **RRF 融合**：SQL 与向量两路按排名合并（`Σ 1/(60+rank)`），`source` 标 `hybrid`；
5. **补两个只读工具**：`getProductDetail(productId)`、`getUsableCoupons()`，注册进 `LeadingTools`；
6. **评测集**：`docs/eval/product_search_golden.json` 50 条，只测检索层，跑出 Recall@10 / MRR / 空结果率基线；
7. **验收**：问"300 以内适合跑步的耳机"能召回语义相近但字面不同的商品；问"这耳机能便宜多少"会先 `searchProducts` 再 `getUsableCoupons`。

---

### Step 6：补齐客服配套接口 + 清理空壳

1. `POST /api/support/conversations/{id}/read`（`{lastReadMessageId}`，不阻断聊天）；
2. `GET /api/support/contact`（服务时间/电话/微信/邮箱，字段可空）；
3. `POST /api/agent/chat` 二选一：实现为调试入口（复用 `AiReply` + 同一套会话），或**直接删掉**。**不要留返回空字符串的接口**；
4. 删除 `ProductToolRegister`（空类、无引用）；
5. **验收**：前端客服相关页面全部走真实接口，无演示降级提示。

---

### Step 7：RAG（复用检索抽象）

1. 售后政策 / FAQ 按标题段落切块（500~800 字，带 `{source, section, docId}`），建 `kb_documents` / `kb_chunks`；
2. 离线 embedding job（与 Step 5 同一条管道，`model_version` 对齐，**query 与文档必须同模型同版本**）；
3. `DocumentRetriever` 实现检索接口：关键词 + 向量两路 RRF；
4. 注册检索工具，回答强制带 `[来源: xxx §n]`；
5. 20 题评测 `{question, expectedDocIds}`，记录命中率 / 引用正确率；
6. **验收**：问"退货要几天"能指出具体条款编号。

---

### Step 8：售后（唯一写操作，放最后）

1. 状态机规则写死在代码（待发货可取消 / 待收货可退货 / 已完成 7 天内可售后 / 已取消只能咨询），**不交给模型判断**；
2. 建 `after_sale_tickets`（含 `idempotency_key` 唯一索引）；
3. 三个工具：`queryOrder`（读、校验归属）、`checkAfterSaleEligibility`（读、查规则）、`createAfterSaleTicket`（写、带幂等键、**只建工单不改订单状态**）；
4. 人工兜底阈值先于模型判断：金额超限 / 30 天内第 N 次 / 敏感词 → 直接 `Reply.status = PENDING_HUMAN`；
5. 所有写操作落 `agent_tool_calls`；
6. **验收**：同一 key 提交两次只产生一条工单；非法状态被拒并说明原因。

---

### Step 9：统一入口（意图路由）

1. 先关键词规则路由（售后 / 导购 / RAG），不足再用模型分类；每次路由记日志；
2. 三组工具注册到同一 Agent，按路由结果决定暴露哪一组（工具越少，模型选对率越高）；
3. **验收**："我的订单能退吗"→售后；"有没有便宜耳机"→导购；"退货政策怎么写的"→RAG。

---

## 四、执行纪律（沿用路线图）

1. 每步先 curl 验证后端，前端最后联调；
2. 工具先只读，写操作放最后（Step 8）；
3. 评测集必须真写出来，改动前后跑数字对比；
4. `userId` 只从 token / `UserContext` 取，**永不信任模型或前端传的 id**；
5. 密钥只走环境变量（`DASHSCOPE_API_KEY`），不进仓库；
6. 新增文件记得 `git add`——本轮就出现过 `SupportServiceImpl` 引用了未跟踪的 `SendMessageVO`，推上去编译不过。

## 五、时间不够时的裁剪

| 可用时间 | 做到哪 |
|---|---|
| 现在 ~ 3 天 | Step 2、5（幂等 + 导购做实），这是最能讲的两块 |
| 1 周 | Step 2~6（幂等 + 记忆 + 日志 + 导购 + 配套接口） |
| 2~3 周 | 加 Step 7 RAG；Step 8/9 往后排 |

> Step 1 已完成，是当前唯一能端到端演示的完整链路；**优先把它打磨到"可复现、可解释"**（幂等 + 工具日志），比继续堆功能更值。
