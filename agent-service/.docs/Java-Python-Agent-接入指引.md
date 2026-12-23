# Java + Python Agent 接入指引

> 本项目已剥离 Spring AI，AI 编排改由独立的 **Python Agent 服务**承担，Java 退回「业务后端 + 网关」。
> 本文给出架构切分、调用流程、两侧待办、接口契约与落地顺序。前端 API 契约保持不变。

---

## 0. 本次解耦做了什么

**移出源码树（纯 Spring AI，备份在 `C:\SalesWithAgent\springai-removed-backup\`，确认无需后可删）：**
- `Config/AiConfig.java` —— `ChatClient` / `TokenCountEstimator` Bean
- `Agent/AiReply.java` —— `ChatClient` 编排循环
- `Agent/LeadingTools.java` —— `@Tool` 工具适配器
- `Agent/AgentToolsRegister/ProductToolRegister.java` —— 空的工具注册占位

**解耦保留（去掉 Spring AI 引用，业务逻辑留下供 Python 回调）：**
- `Agent/HProductsRetriever.java` —— 去掉 `EmbeddingModel`，保留 SQL 过滤召回
- `Repository/SupportRepository.java` —— 去掉 `TokenCountEstimator`，`token_count` 暂存字符数（真实计数交给 Python）
- `Service/Impl/SupportServiceImpl.java` —— 注入改为 `replyProvider` 接口

**新增接缝：**
- `Agent/PythonAgentReply.java` —— `replyProvider` 的占位实现，**这就是你接 Python 的落点**

**配置/依赖：**
- `pom.xml` 移除 `spring-ai-bom` 与 `spring-ai-starter-model-openai`
- `application.yaml` 移除 `spring.ai` 段 → **Java 启动不再需要 `DASHSCOPE_API_KEY`**（改由 Python 持有）

**保留不动的业务资产（Python 工具要回调它们）：**
- `Agent/AgentService/ProductSearchService.doSearch(query, Slot)` —— 召回→回表→拼文本
- `Agent/ProductsRetriever` 接口 + `HProductsRetriever` SQL 实现
- `Repository/SupportRepository` —— `agent_conversations` / `agent_messages` 持久化、`getAgentContexts` 取上下文
- `Agent/AgentController` `POST /api/agent/chat`、`Service/AgentService`（网关接缝）
- `Agent/Reply` / `Common/ReplyStatus`、`DTO/Slot` / `DTO/Candidate`

验证：`./mvnw -DskipTests compile` 通过，源码无任何 `org.springframework.ai` 引用。

---

## 1. 目标架构与职责切分

| 层 | 技术 | 职责 | 端口 |
|---|---|---|---|
| 前端 | Vue3 (global) | 聊天 UI、SSE 流式渲染、商品/订单业务页 | 8080 同源 |
| 业务后端 + 网关 | **Java / Spring Boot** | JWT 鉴权、商品/订单/优惠券 CRUD、事务、MySQL/Redis、对 Python 暴露内部数据接口、转发与 SSE 透传 | 8080 |
| Agent 服务 | **Python / FastAPI + LangGraph** | LLM 编排、工具循环、记忆、RAG/向量库、Prompt | 8000 |

**铁律：**
- Python **不直连 MySQL/Redis**，一切业务数据通过回调 Java 内部接口获得。
- 前端只认 Java 的既有 API（`/api/agent/chat`、`/api/support/**` 等），**契约不变**。
- 鉴权在 Java 网关完成，`userId` 以内部可信头透传给 Python，Python 回调时带上，防越权。

---

## 2. 完整调用流程

```
用户输入「300 以内跑步耳机」
   │
   ▼
[Vue] ──POST /api/agent/chat (JWT)──▶ [Java 网关 AgentController]
                                        │ ① 验 JWT，取 userId
                                        │ ② 转发 message + userId + conversationId
                                        ▼
                                   [Python Agent /chat]
                                        │ ③ LLM 解析意图 → 决定调工具
                                        │ ④ search_products(query, priceMax=300, scene=跑步)
                                        ▼
                                   [Python @tool] ──HTTP──▶ [Java /internal/products/search]
                                        │                   │ ⑤ ProductSearchService.doSearch
                                        │                   │    HProductsRetriever SQL 召回 + 回表
                                        │◀──商品文本/JSON────┘
                                        │ ⑥ LLM 组织推荐话术（可再调评价工具做 RAG）
                                        ▼
[Vue] ◀──SSE token── [Java 网关 SSE 透传] ◀──流式── [Python Agent]
   │ ⑦ 渲染推荐 + 文字
   ▼
点卡片 → 原有 /api/products/{id} 详情页（业务闭环）
```

客服会话路径（`/api/support/**`）同理：`SupportServiceImpl.sendMessage` → `replyProvider.reply`
（现 `PythonAgentReply` 占位）→ 改为 HTTP 转发 Python → `SupportRepository.insertReply` 落库。

---

## 3. Java 侧待办

### 3.1 暴露内部数据接口（供 Python 工具回调）
新增 `InternalController`，路径前缀 `/internal/**`，**不走用户 JWT，改用内部共享密钥头**（如 `X-Internal-Token`，配置 `app.internal.token`），仅允许 Python 服务调用。

建议先暴露：
- `POST /internal/products/search` → `ProductSearchService.doSearch(query, slot)`
  请求体：`{ "query": "...", "slot": { "category": "...", "priceMax": 300, "scene": "跑步", "sort": "销量" } }`
  `Slot` 字段：`category / priceMin / priceMax / scene / color / brand / sort / inStock`
- `GET /internal/products/{id}` → 商品详情（复用 `ProductsService.getProduct`）
- `GET /internal/products/{id}/reviews` → 评价（RAG 答疑用）
- `GET /internal/conversations/{id}/context?beforeMessageId=` → `SupportRepository.getAgentContexts`（多轮记忆）

> 返回统一用现有 `Result<T>` 包装即可，Python 侧解 `data`。

### 3.2 把占位接缝改成 HTTP 转发
`Agent/PythonAgentReply.reply(...)` 当前返回「暂未启用」。改为：
- 用 `RestClient`/`WebClient` POST 到 `${app.agent.base-url}/chat`
- 透传 `conversationId / currentMessageId / userId / message`
- 把 Python 返回的正文包成 `Reply.ai(text)`；失败回 `Reply` + `ReplyStatus.FAILED`
- 配置项：`app.agent.base-url: http://127.0.0.1:8000`

### 3.3 网关 `/api/agent/chat` 接 Python（可选流式）
`Service/Impl/AgentServiceImpl.agentChat` 当前 `return ""`。改为转发 Python；
若要流式，用 `SseEmitter`（WebMVC）把 Python 的 SSE 逐 token 透传给前端。

### 3.4 鉴权透传
网关验完 JWT 后，把 `userId` 放进转发请求的内部头；Python 回调 `/internal/**` 时携带，
Java 内部接口据此做数据归属校验（如「查我的订单」）。

---

## 4. Python 侧搭建步骤

### 4.1 项目结构（新建独立目录，如 `agent-service/`）
```
agent-service/
  app/
    main.py            # FastAPI 入口，/chat 端点
    graph.py           # LangGraph 编排：意图→工具循环→生成
    tools.py           # @tool：回调 Java /internal/**
    llm.py             # qwen 接入（dashscope compatible-mode）
    schemas.py         # 请求/响应 pydantic 模型
    config.py          # JAVA_BASE_URL / INTERNAL_TOKEN / DASHSCOPE_API_KEY
  requirements.txt
  .env
```

### 4.2 依赖
```
fastapi
uvicorn[standard]
langchain
langgraph
langchain-openai        # 走 dashscope 的 OpenAI 兼容端点
httpx                   # 回调 Java
pydantic
python-dotenv
```

### 4.3 接 qwen（与原 Spring AI 同一模型）
```python
from langchain_openai import ChatOpenAI
llm = ChatOpenAI(
    model="qwen-plus",
    api_key=os.environ["DASHSCOPE_API_KEY"],
    base_url="https://dashscope.aliyuncs.com/compatible-mode/v1",
    temperature=0.3,
)
```

### 4.4 工具 = 包 Java 内部接口
```python
from langchain_core.tools import tool
import httpx

@tool
def search_products(query: str, category: str = "", price_max: float = 0, scene: str = "") -> str:
    """按用户描述搜索商品。把口语改写成独立检索句，预算填 price_max，不要猜类目。"""
    r = httpx.post(f"{JAVA_BASE_URL}/internal/products/search",
                   headers={"X-Internal-Token": INTERNAL_TOKEN},
                   json={"query": query, "slot": {"category": category, "priceMax": price_max, "scene": scene}})
    return r.json()["data"]
```
> 工具描述直接沿用原 `LeadingTools` 里那套改写规则（去口语、补代词、价格走参数）。

### 4.5 编排与记忆
- 用 LangGraph 建「LLM → 工具 → LLM」循环（`create_react_agent` 起步即可）。
- 多轮记忆：调 Java `/internal/conversations/{id}/context` 取历史，拼进 prompt；
  落库仍由 Java `SupportRepository` 负责（Python 不写库）。

### 4.6 `/chat` 端点（先非流式，后 SSE）
接收 `{message, conversationId, userId, history?}`，跑编排，返回 `{content}`；
流式版用 `StreamingResponse` 吐 SSE，Java 网关透传。

---

## 5. Java ↔ Python 接口契约（建议）

**Java → Python `POST /chat`**
```json
{ "message": "300以内跑步耳机", "conversationId": 12, "userId": 3, "currentMessageId": 88 }
```
**Python → Java（非流式）**
```json
{ "content": "为你找到这几款…", "status": "SENT" }
```
**Python → Java 工具回调 `POST /internal/products/search`**
```json
{ "query": "适合跑步佩戴的运动耳机", "slot": { "priceMax": 300, "scene": "跑步" } }
```
流式时 Python 以 `text/event-stream` 逐 token 输出，Java `SseEmitter` 原样转发。

---

## 6. 落地顺序（里程碑）

1. **M1 打通管道**：Python 起 FastAPI `/chat` 返回固定字符串；Java `PythonAgentReply` 转发它 → 前端客服气泡能看到回复。
2. **M2 接 qwen 单轮**：Python 接 `qwen-plus`，无工具，纯对话跑通。
3. **M3 工具回调**：Java 暴露 `/internal/products/search`；Python `search_products` 工具接入 → 能搜真实商品并推荐。
4. **M4 多轮记忆**：接 `/internal/conversations/{id}/context`，「那个/再便宜点」能补全。
5. **M5 流式**：Python SSE + Java `SseEmitter` 透传，前端逐字渲染。
6. **M6 RAG（可选 v2）**：商品向量化（Python 侧向量库），评价 grounded 答疑。

---

## 7. 验收清单

- [ ] `./mvnw -DskipTests compile` 通过，无 `org.springframework.ai` 引用
- [ ] Java 启动**不需要** `DASHSCOPE_API_KEY`；Python `.env` 持有它
- [ ] 前端既有 API 契约未变（商品/订单/客服列表照常）
- [ ] 客服发消息 → 经 Java 网关 → Python → 工具回调 Java 检索 → 回复落库并渲染
- [ ] Python 未直连数据库；`/internal/**` 有内部密钥校验
- [ ] 「查我的订单」类工具带 `userId`，不越权
- [ ] 流式（M5）前端逐字输出，无整页卡顿

---

## 8. 本地运行

```bash
# Java（8080，无需 DASHSCOPE_API_KEY）
cd SalesWIthAgent && ./mvnw spring-boot:run

# Python（8000）
cd agent-service && uvicorn app.main:app --port 8000
# .env: DASHSCOPE_API_KEY=sk-xxx  JAVA_BASE_URL=http://127.0.0.1:8080  INTERNAL_TOKEN=xxx
```

> 改前端静态资源后仍需 `cp` 到 `target/classes/static` 才生效（devtools 约定）。
> 遇 8080「already in use」先 `netstat` 看是否真有 LISTENING，残留 socket 稍候即消。

---

## 9. 备注

- 本次只解耦 Spring AI，**未触碰其它既有 bug**（如 `AgentServiceImpl` 原空实现、检索器向量通道待实现等），按里程碑推进即可。
- 备份目录 `springai-removed-backup/` 里的 4 个类仅作参考，确认 Python 路径稳定后可删除。