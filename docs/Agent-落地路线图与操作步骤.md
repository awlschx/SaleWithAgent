# Agent 落地路线图与操作步骤

> 目标：按**企业级生产标准**接入三类 Agent 能力，而不是做三个互不相干的 demo。
> 适用范围：拾光百货（Spring Boot 4.0.9 / Java 21 / JdbcTemplate / Vue3 无构建前端）
> 与既有文档的关系：接口现状见 `docs/未完成接口清单.md`，项目约定见《项目总览与上下文索引》。

---

## 0. 总原则：一套内核 + 三次场景接入

三类 Agent 的差别只在**两件事**：上下文从哪来、工具做什么。

| | 上下文来源 | 工具性质 | 风险 |
|---|---|---|---|
| ① 售后 | 订单 / 用户数据 | **写操作**（建工单） | 高 |
| ② 导购 | 商品 / 库存 / 券 | 只读查询 | 低 |
| ③ RAG | 知识文档 | 检索（只读） | 低 |

其余全部共用：模型接入、工具注册、会话与消息、调用日志、评测体系、降级开关。

### 0.1 推荐顺序

```
Step 0  地基（横切能力，与场景无关）
Step 1  导购    ← 最薄的一条端到端，验证工具调用链路
Step 2  RAG     ← 复用 Step 1 的检索抽象，只加文档管道
Step 3  售后    ← 最后做，因为唯一涉及写操作与钱
Step 4  统一入口（意图路由）
```

### 0.2 三种反模式（都要避开）

| 反模式 | 后果 |
|---|---|
| 三个并行开 | 三套日志、三套会话、三套评测，最后合不起来 |
| 严格串行到 100% 再开下一个 | RAG 时发现检索抽象写死在商品场景，被迫重构 |
| 先做售后 | 一上来碰写操作，没有评测和日志支撑，调试成本最高 |

### 0.3 企业级的五个检查点（贯穿全程）

| 要素 | 要求 | 与商品数量有关吗 |
|---|---|---|
| 架构可演进 | 换存储不改业务代码 | 无关 |
| 离线 / 在线分离 | 索引构建走离线任务，线上只读 | 无关 |
| 有度量 | 评测集 + 指标数字 | 无关 |
| 可观测 | 每次调用可归因 | 无关 |
| 可运维 | 降级开关、灰度、成本控制 | 无关 |

**核心判断**：企业级不是"技术更重"，是"每个决定有依据、每个环节能度量、每种失败有预案"。给 16 件商品上 Milvus 是减分项。

---

## 1. Step 0：地基（3~5 天）

### 1.1 打通模型调用

**动什么**：`src/main/resources/application.properties`

```properties
spring.ai.openai.api-key=${OPENAI_API_KEY}
spring.ai.openai.base-url=${OPENAI_BASE_URL:https://api.openai.com}
# 注意：Spring AI 2.0.1 起 chat.options.* 已弃用（元数据带 deprecation），改用 chat.*
spring.ai.openai.chat.model=${OPENAI_MODEL:gpt-4o-mini}
spring.ai.openai.chat.temperature=0.3
spring.ai.openai.chat.max-tokens=2048
spring.ai.openai.timeout=30s
spring.ai.openai.max-retries=1
```

> 密钥只走环境变量，**不要写进仓库**。

先只写一个最简接口，不接工具：

```
POST /api/agent/ping   { "message": "你好" }  →  { "reply": "..." }
```

**产出**：模型能回一句话
**验收**：curl 返回文本，不是 500

> 这一步不通，后面全是空转。

### 1.2 建三张表

```sql
-- 会话
CREATE TABLE agent_conversations (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  title VARCHAR(100),
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  KEY idx_user_time (user_id, updated_at)
);

-- 消息
CREATE TABLE agent_messages (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  conversation_id BIGINT NOT NULL,
  role VARCHAR(10) NOT NULL,          -- user / assistant / tool
  content TEXT,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_conv_id (conversation_id, id)
);

-- 工具调用（最重要的一张表）
CREATE TABLE agent_tool_calls (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  message_id BIGINT,
  tool_name VARCHAR(64) NOT NULL,
  args TEXT,
  result TEXT,
  status VARCHAR(10) NOT NULL,        -- ok / error / denied
  cost_ms INT,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_msg (message_id),
  KEY idx_tool_time (tool_name, created_at)
);
```

`agent_tool_calls` 是后续**调试、归因、面试素材**的唯一来源，不要省。

### 1.3 工具契约

```java
public interface AgentTool {
    String name();
    String description();                 // 给模型看，决定它会不会选
    Map<String, Object> schema();         // 参数约束
    boolean readOnly();                   // 写操作需要额外护栏
    Object execute(Map<String, Object> args, AgentContext ctx);
}

public class AgentContext {
    Long userId;          // 来自 UserContext，模型无法伪造
    Long conversationId;
}
```

**铁律**：`userId` 从 `UserContext` 取，工具内部**再校验一次权限**，永远不信任模型传的 id。

### 1.4 调用日志

在工具执行处包一层统一记录：

```
start → execute → { tool_name, args 摘要, result 摘要, status, cost_ms }
```

**验收**：调一次工具，`agent_tool_calls` 有一条记录。

### 1.5 最小闭环

```
POST /api/agent/chat   { conversationId, message }  →  { reply, toolCalls[] }
```

先只注册一个**最无害的只读工具**：`getOrderStatus(orderNo)`（复用 `OrdersService.getOrderDetail`）。

**验收**：说"帮我查订单 SG2026…" → 日志里能看到模型选中该工具、参数正确。

### Step 0 退出条件

- [ ] `/api/agent/ping` 可用
- [ ] 三张表建好
- [ ] `AgentTool` 契约 + 日志记录器就位
- [ ] `/api/agent/chat` 能完成一次「选工具 → 执行 → 出话术」

---

## 2. Step 1：导购（1~2 周）

### 2.1 槽位表（不要用提示词代替）

固定字段：

```
category / keyword / priceMin / priceMax / scene / color / brand / sort
```

**每轮 LLM 只输出「要改的字段」**，由代码 merge：

```
第1轮 "便宜点的跑步耳机" → { keyword: 跑步耳机, priceMax: 300 }
第2轮 "预算到 800"       → { priceMax: 800 }     ← 覆盖，不是叠加
第3轮 "换个白色的"       → { color: 白色 }
```

**验收**：用假 JSON 写单测测 merge，不调模型。

### 2.2 检索抽象（整套能力的核心）

```java
public interface ProductRetriever {
    List<Candidate> retrieve(String semanticQuery, Slots slots, int topK);
}

public class Candidate {
    long productId;
    double score;
    String source;        // "sql" / "keyword" / "vector" —— 必须有，用于归因
}
```

第一个实现先走现有 `ProductsRepository`（关键词 + 白名单排序）。

**验收**：能替换实现（写一个假实现跑通单测）。

### 2.3 注册三个只读工具

| 工具 | 复用 |
|---|---|
| `searchProducts(slots)` | `ProductRetriever` |
| `getProductDetail(productId)` | `ProductsService.getProduct` |
| `getUsableCoupons()` | `CouponsService` |

**验收**：能完成组合调用（"这个耳机能便宜多少" → 先搜商品再查券）。

### 2.4 生成层加约束

提示词明确：**只能引用候选结果里的字段**，不许编价格、库存、优惠。

**验收**：问不存在的商品，应答"不确定"而不是编造。

### 2.5 评测集（Step 1 最重要的交付物）

`docs/eval/product_search_golden.json`：

```json
[
  { "query": "跑步用的降噪耳机",
    "expected": [3, 7],
    "intent": { "category": "数码", "priceMax": 500 } }
]
```

写 50 条。**评测只测检索层，不测 LLM**（LLM 有随机性，不适合回归）。

| 指标 | 含义 |
|---|---|
| Recall@10 | 期望商品有多少落在前 10 |
| MRR | 第一个正确结果排第几 |
| 空结果率 | 多少 query 一条都没召回 |

**验收**：跑出基线数字（例：`Recall@10 = 0.62`）。这个数字是后续所有优化的参照系。

### 2.6 链路日志

每次请求记录：

```
slots → 各路召回数量 → 融合后 top10 → 耗时 → 是否降级
```

**验收**：给一个"搜得不准"的 query，能从日志判断是**槽位拆错**还是**召回缺失**。

### Step 1 退出条件

- [ ] 50 条评测集，跑出基线数字
- [ ] 三个工具能被正确调用
- [ ] 有降级路径（检索异常返回空 + 提示，不 500）
- [ ] 能从日志归因

---

## 3. Step 2：RAG（1 周，复用 Step 1 内核）

### 3.1 文档准备与切分

来源：售后政策、商品说明、FAQ。

规则：按标题/段落切，500~800 字一块，**每块带元数据** `{ source, section, docId }`。

表：`kb_documents`、`kb_chunks`

**产出标准**：切出来的块能独立读懂，不能一句话被拦腰截断。

### 3.2 离线 embedding 任务

可重复执行的 job：读 chunks → 调 embedding → 写向量 → 打 `index_version`。

**要点**：
- 构建期间线上仍用旧索引
- 换模型可全量重建
- query 与文档必须**同模型同版本**，版本不符直接拒绝服务

### 3.3 复用检索抽象

`DocumentRetriever` 实现同一套检索接口，先关键词 + 向量两路，**RRF 融合**（按排名合并，不做分数加权）。

### 3.4 注册检索工具 + 强制引用

回答里必须出现 `[来源: 售后政策 §3]`。

**验收**：问"退货要几天" → 答案能指出具体条款。

### 3.5 评测

20 题 `{ question, expectedDocIds }`，指标：命中率、引用正确率。

### Step 2 退出条件

- [ ] 文档能离线建成索引并带版本号
- [ ] 两路召回 + RRF 融合
- [ ] 每条回答可溯源
- [ ] 20 题评测有记录

---

## 4. Step 3：售后（1~2 周，最后做）

### 4.1 状态机规则表（写死在代码里）

```
待发货 → 可取消
待收货 → 可申请退货
已完成 → 7 天内可售后
已取消 → 只能咨询
```

**这是代码常量/配置，永不交给模型判断。**

### 4.2 工单表

```sql
CREATE TABLE after_sale_tickets (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  order_no VARCHAR(32) NOT NULL,
  user_id BIGINT NOT NULL,
  reason VARCHAR(500) NOT NULL,
  status TINYINT NOT NULL DEFAULT 0,      -- 0待处理 1处理中 2已完成 3已关闭
  idempotency_key VARCHAR(64) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uk_idem (idempotency_key),
  KEY idx_user_time (user_id, created_at)
);
```

### 4.3 工具注册（只读 / 写分离）

| 工具 | 类型 | 说明 |
|---|---|---|
| `queryOrder(orderNo)` | 读 | 校验归属 |
| `checkAfterSaleEligibility(orderNo)` | 读 | 查规则表，返回"能不能、为什么" |
| `createAfterSaleTicket(orderNo, reason)` | **写** | 带幂等键，**只建工单，不改订单状态** |

**关键护栏**：模型**永远没有"直接改订单状态"的工具**。实际处理走人工/后台流程。

### 4.4 幂等 + 审计

- `Idempotency-Key` 由前端生成，唯一索引去重
- 所有写操作落 `agent_tool_calls`（who / when / what）

**验收**：同一 key 提交两次，只产生一条工单。

### 4.5 人工兜底阈值（先于模型判断）

- 金额 > X
- 同一用户 30 天内第 N 次
- 命中敏感词（投诉 / 曝光 / 律师）

→ **直接转人工，不进模型**。

### Step 3 退出条件

- [ ] 规则表覆盖全部订单状态
- [ ] 重复请求不重复执行
- [ ] 非法状态被拒并说明原因
- [ ] 超阈值自动转人工

---

## 5. Step 4：统一入口（3~5 天）

### 5.1 意图路由

先规则（关键词），规则不足再用模型分类；**每次路由都记日志**（便于归因）。

### 5.2 工具集合并

三个场景的工具注册到同一个 Agent，由路由结果决定**暴露哪一组**。

### 5.3 验收

| 输入 | 应路由到 |
|---|---|
| "我的订单能退吗" | 售后 |
| "有没有便宜耳机" | 导购 |
| "退货政策怎么写的" | RAG |

---

## 6. 时间表与执行纪律

| 阶段 | 时间 | 不可省的产出 |
|---|---|---|
| Step 0 | 3~5 天 | 日志表、工具契约、最小闭环 |
| Step 1 | 1~2 周 | **评测集 + 基线数字** |
| Step 2 | 1 周 | 引用溯源 + 评测 |
| Step 3 | 1~2 周 | 幂等 + 审计 + 人工兜底 |
| Step 4 | 3~5 天 | 路由日志 |

### 三条纪律

1. **每步都用 curl 验证，前端最后再接**——前端联调会掩盖后端问题
2. **Step 1 的评测集必须真的写出来**——没有它，后续优化都是拍脑袋
3. **工具先只读，写操作放最后**——顺序错了调试成本翻倍

### 时间不够时怎么裁

| 可用时间 | 建议 |
|---|---|
| 2 周 | Step 0 + Step 1，评测和日志不能省 |
| 4 周 | Step 0~2（共享内核，性价比最高） |
| 6 周+ | 全做，售后放最后 |

---

## 7. 与现有代码的对接点

| 能力 | 复用现有 |
|---|---|
| 身份 | `UserContext`（拦截器已注入 userId） |
| 订单查询 | `OrdersService.getOrderDetail(orderNo, userId)`（已含归属校验） |
| 商品 | `ProductsService.getProduct` / `ProductsRepository` |
| 优惠券 | `CouponsService.mineCoupons` |
| 异常约定 | `BizException` + `ErrorCode` |
| 返回体 | `Result.ok(...)` |
| 鉴权白名单 | `Config/WebMvcConfig`（Agent 接口不要加白名单，必须登录） |

---

## 8. 验收总清单

- [ ] 每次检索能回答「哪一路召回的、各路得分多少」
- [ ] 评测集能跑出数字，且改动前后可对比
- [ ] 模型调用超时 / 故障有降级路径
- [ ] 写操作有幂等与审计
- [ ] 工具内部二次校验身份
- [ ] 换一个检索引擎实现，业务代码不改

---

## 9. 附录：面试自测五问

1. **为什么这么选？**（为什么 pgvector 而不是 Milvus / 为什么两路召回）
2. **数据量涨 100 倍怎么办？** 哪个环节先崩、怎么扩
3. **效果怎么验证？** 评测集和指标是什么
4. **线上出问题怎么办？** 超时、空召回、模型乱调工具，分别怎么处理
5. **怎么知道是哪一步错了？** 从哪张表、哪条日志查起

**能答好这五问的项目，胜过用了很多中间件但说不清为什么的项目。**
