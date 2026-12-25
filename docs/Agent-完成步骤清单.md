# Agent 完成步骤清单

> 更新时间：2026-12-24
> 当前阶段：**阶段 0（交易一致性）+ 销量口径 + 阶段 1（Outbox + 消费者）+ 阶段 1.5（Kafka 接入）+ traceId 全链路 + 秒杀 Step 1（建表 / 待支付 / 支付回调前置）+ 秒杀 Step 2a（落单消费者）+ 秒杀 Step 2b（Lua 受理 / 用户槽位 / Stream 中继 / Kafka 生产者）+ 秒杀 Step 3（统一释放：系统失败回池 / 15 分钟超时 / 用户取消 / 活动结束退商品库存，DB 编排已用 fake Redis 验证；真实 Redis/Kafka 运行时待环境联调）+ 秒杀 Step 4（卡住清扫 / 对账隔离 / 冻结解冻 / 管理接口，见第十四节）+ 前端订单列表/详情「待支付」展示与倒计时（见第十五节）+ Python 客服内部接口 P0/P1（订单/优惠券/试算/评价/购物车/收藏/地址，见第十三节）+ 订单售后 v1（仅退款/退货退款 + 模拟退款 + 前端申请/进度页 + 订单售后摘要与冲突操作保护，见第十六节）+ 秒杀补齐（提交结果查询 API + 活动展示/提交页轮询 + 模拟确认支付 + 秒杀售后退款/资格4/库存回补 + 秒杀 Outbox 事件 + 指标告警面板，见第十七节）+ 首页「限时秒杀」真实活动展示与「立即抢购」入口/商品定位（见第十八节）+ 管理员控制台（活动管理/对账差异/售后审核/运行概览 + 活动列表接口与活动商品展示字段，见第十九节）+ 独立管理员账号与用户/管理员登录分流（admin_user + typ=ADMIN JWT，移除 X-Admin-Token，见第二十节）+ 重复抢购已有成功订单的前端错误提示修复（existingOrder/orderStatus，见第二十一节）+ 商城后台扩展（四类管理员 RBAC、管理员账号管理、商品/订单/优惠券/轮播图管理、手动提前结束活动、OPEN 差异强制禁止解冻、飞书告警，见第二十三节）+ 告警历史/确认/静默与业务经营看板（seckill_alert_event + 提醒周期 + 经营看板，见第二十五节）+ Java 售后规则元数据化/Java precheck 权威决策/Python 政策逐条对齐/RAG 重建回执与发布 manifest（见第二十七节）+ 举报中心/意见反馈数据落库（reports/feedbacks + POST /api/reports、POST /api/feedback，见第三十一节）+ 经营看板 GMV 趋势图（前端 SVG 折线/面积图，见第三十二节）+ Elasticsearch 商品搜索升级（商品描述/详情字段 + ES 索引/MySQL 降级/重建接口，见第三十五节）+ ES 拼音检索（analysis-pinyin 插件/索引 v2/拼音与首字母查询，见第三十六节）+ 搜索误召回修复（中文查询不查拼音字段/短字段拼音/默认相关性排序/索引 v3，见第三十七节）+ 客服头像替换（support-avatar.png，见第三十九节）+ 客服头像后端下发（agentAvatar 配置下发，见第四十节）+ 官方客服聊天背景图（support-chat-bg.webp，见第四十一节）+ 品牌更名为深星空（前端/客服/Agent 提示词/数据迁移，见第四十二节）+ 系统稳定性加固（客服任务恢复/会话并发/HITL 绑定/Outbox 租约/秒杀动态熔断/Agent 全链路超时/死信恢复/语义记忆重试/故障回归，见第四十三节）** 已完成；阶段 2（服务拆分 / RocketMQ / CDC）未开始；Repository 层重复代码提取已完成（见第八节）。
> 交易主链路仍为单库事务；Outbox 支持 `in-process`（默认，无 broker）和 `kafka`（真实 broker，等 ack）两种投递模式。

---

## 一、改动前的现状盘点

| 现状 | 风险 | 本轮处理 |
|---|---|---|
| `OrdersRepository.addOrders` 全程不扣库存，`stock` 只读展示 | 并发下必然超卖 | 已改为带条件 UPDATE 原子扣减 |
| 优惠券“先查 used 再 DELETE”，且删除后订单 `user_coupon_id` 悬空 | 并发重复用券；退款/对账无法还原 | 改为 `used/used_at/order_no` 状态机，取消可退回 |
| `orders.status` 裸 UPDATE，无前置状态校验 | 已完成订单可被改回已取消；取消不回补库存/券 | 状态机 + `FOR UPDATE` 行锁 + 补偿 |
| 取消订单时 `DELETE order_items` | 明细丢失，无法对账 | 取消保留明细，仅改状态 |
| `addOrders` 与 `calcOrder` 两套计价逻辑 | 金额漂移；下单时门槛未命中仍记录优惠金额 | 收敛为 `priceOrder`，两边共用 |
| 订单号 `SG + LocalDateTime` 含 `:`、`.`，无重试 | 对外单号不友好；唯一键冲突直接报错 | 改为 22 位 `SGyyyyMMddHHmmssSSS+3随机`，冲突重试 3 次 |
| 订单列表按状态过滤 SQL 少一个 `?` 占位符 | 带状态查询会抛参数绑定异常 | 已修复 |
| 下单未校验地址归属、取消/收货未校验订单归属 | 可用别人地址下单、取消别人订单 | 已按 `userId` 校验 |
| 领券“查库存 → 插入 → +1”非原子 | 最后一张券并发超发 | 改为 `UPDATE ... WHERE claimed_count < total_stock` |
| `products.sales` 从不随订单变化 | “已售”是死数据，销量排序失真 | 新增销量口径：下单计入、取消回退、历史单不回退 |

---

## 二、代码改动清单

### 数据库（阶段 0：`docs/sql/stage0_hardening.sql`）

- `orders.stock_deducted`：1=本单已扣库存；0=历史订单（旧逻辑从未扣过库存）。
- `orders.sales_counted`：1=本单件数已计入 `products.sales`；0=历史订单，取消时不回退销量。
- `orders.idempotency_key` + `UNIQUE(user_id, idempotency_key)`：同用户同键只落一单。
- `user_coupons(order_no)` 普通索引：取消时按订单号回查/退回。
- 已有 `orders.uk_order_no`、`user_coupons.used_at/order_no` 直接复用，未重复建列。
- 销量字段迁移：`docs/sql/sales_metric.sql`（幂等，正常输出 `SALES_SCHEMA_OK`）。

> 迁移脚本已改为**幂等**（`information_schema` 判断 + 动态 SQL），可重复执行；正常输出最后一行是 `STAGE0_SCHEMA_OK`。
>
> 如果在客户端里看不到这两个字段，先确认自己连的是哪个库：
> ```sql
> SELECT DATABASE() AS db, @@hostname AS host, @@port AS port;
> SHOW COLUMNS FROM orders LIKE 'stock_deducted';
> SHOW COLUMNS FROM orders LIKE 'idempotency_key';
> ```
> 本机同一 MySQL 实例里还有 `sky_take_out.orders`（另一个项目的表），字段完全不同；客户端默认库如果停在 `sky_take_out`，就会“看不到”这两个字段。

### 数据库（阶段 1：`docs/sql/stage1_outbox.sql`）

- `outbox_event`：可靠事件表（event_id、payload、status、retry、租约、trace_id）。
- `consume_log`：消费者幂等记录，主键 `(event_id, consumer_name)`。
- `user_notifications`：通知消费者写入的站内信。
- `product_search_doc`：搜索索引投影（DB 版；接 ES 后替换消费者实现）。
- `agent_user_context`：AI 上下文缓存（最近 5 单摘要）。
- 迁移幂等，正常输出 `STAGE1_SCHEMA_OK`。

### Java

| 文件 | 改动 |
|---|---|
| `Repository/OrdersRepository.java` | 重写下单事务；新增 `priceOrder`、`insertOrder`、`lockOrder`、`releaseStock`、`increaseSales`、`decreaseSales`；库存/券原子扣减；取消保留明细并补偿；状态机；订单号生成与重试；列表筛选修复 |
| `Repository/CouponsRepository.java` | `consumeCoupon` / `releaseCoupon`；`clickCoupons` 原子占名额；`deleteCoupons` 按用户+未使用限定；过期券查询过滤 |
| `Repository/AddressRepository.java` | 新增 `getAddressByIdAndUserId`，下单校验地址归属 |
| `Entity/OrdersEntity.java` | 增加 `stockDeducted`、`salesCounted`、`idempotencyKey` |
| `Controller/OrdersController.java` | 读取 `Idempotency-Key` 头；取消/收货透传 `userId` |
| `Service/OrdersService(+Impl)` | 签名增加 `idempotencyKey` / `userId`；下单事务设为 `READ_COMMITTED`（保证幂等并发重放能看到刚提交的订单） |
| `Controller/CouponsController.java` / `Service(+Impl)` | 删除券按当前用户限定 |
| `Common/GlobalExceptionHandler.java` | 业务异常优先返回自定义 message（如「商品「X」库存不足」） |
| `Constant/ErrorCode.java` | 新增 `STOCK_NOT_ENOUGH(40010)`、`ORDER_STATUS_INVALID(40011)` |
| `Outbox/OutboxRepository.java` | `append`（同事务写事件）、`claimBatch`（SKIP LOCKED + 租约）、`markSent/Retry/Failed`、积压统计 |
| `Outbox/OutboxRelay.java` | 定时轮询、按事件类型分发消费者、指数退避、DLQ、Micrometer 指标 |
| `Outbox/OutboxConsumer.java` / `ConsumeLog.java` | 消费者契约 + `(event_id, consumer_name)` 幂等 |
| `Outbox/CartCleanupConsumer.java` | 按事件里的 `cartItemIds` 精确清购物车 |
| `Outbox/NotificationConsumer.java` | 订单提交/取消写站内信 |
| `Outbox/SearchIndexConsumer.java` | 商品搜索投影 upsert |
| `Outbox/AgentContextConsumer.java` | 用户最近订单摘要写入 AI 上下文缓存 |
| `Repository/OrdersRepository.java` | 下单/取消写 Outbox 事件；移除同步清购物车；记录下单时命中的 `cartItemIds` |
| `SalesWIthAgentApplication.java` | `@EnableScheduling` |
| `application.yaml` | `app.outbox.*` 配置（batch、间隔、租约、最大重试） |
| `static/js/store.js` + `Checkout.js` | 下单成功后本地乐观移除已购商品，避免异步清理期间把旧购物车拉回来 |
| `pom.xml` | 新增 `spring-boot-starter-kafka`（Boot 4 拆分模块后，只有 `spring-kafka` 不会自动配置 `KafkaTemplate`） |
| `Outbox/OutboxPublisher.java` | 投递端口：in-process / Kafka 两种实现 |
| `Outbox/OutboxMessageDispatcher.java` | 共享消费者分发器（listener 与 in-process 复用） |
| `Outbox/InProcessOutboxPublisher.java` | 默认模式，直接分发消费者 |
| `Outbox/KafkaOutboxPublisher.java` | `KafkaTemplate.send(...).get()` 等 broker ack 后返回；写 event_id/event_type/trace_id 头 |
| `Outbox/KafkaOrderEventListener.java` | `@KafkaListener` 还原 `OutboxEvent`，调用 dispatcher；异常交给 Kafka 重试/DLT |
| `Outbox/KafkaOutboxConfig.java` | 类型化 producer/consumer 工厂、topic、监听工厂、`DefaultErrorHandler` + DLT |
| `application.yaml` | `app.outbox.mode`、`spring.kafka.*`、topic/group/partitions |
| `Common/TraceContext.java` | MDC traceId 作用域：设置/恢复，保证异步线程不串号 |
| `Common/TraceIdFilter.java` | HTTP 入口读取/生成 `X-Request-Id`，写 MDC、回写响应头、请求结束清理 |
| `Outbox/OutboxRelay.java` / `OutboxMessageDispatcher.java` / `KafkaOrderEventListener.java` | 处理事件前用事件里的 traceId 恢复 MDC，日志/消费者全链路可串 |

---

## 三、业务行为变化（改动前 → 改动后）

### 1. 下单

**改动前**：算钱 → 删券 → 插订单 → 插明细 → 删购物车。库存不动，金额算错也不回滚。

**改动后（同一事务）**：

1. 幂等快路径：`user_id + Idempotency-Key` 已存在则直接返回原订单，不再扣任何东西。
2. 只读定价：一次读商品价格/名称/库存；校验券归属、`used`、过期；未达门槛不核销、不给优惠（返回 `couponMessage`）。
3. 校验地址属于当前用户。
4. 插入订单壳（带幂等键、`stock_deducted=1`）。若并发撞唯一键，锁定读取出已有订单并直接返回。
5. 逐件 `UPDATE products SET stock = stock - ? WHERE id = ? AND stock >= ?`，影响 0 行即整单回滚。
6. 核销券 `UPDATE user_coupons SET used=1, used_at=NOW(), order_no=? WHERE ... AND used=0`，影响 0 行即整单回滚。
7. 写明细（价格、名称、规格为下单时刻快照）。
8. 清购物车（仍在主链路，阶段 1 迁移到事件）。

### 2. 取消订单

**改动前**：`UPDATE status='已取消'` + `DELETE order_items`，库存/券都不动。

**改动后**：

- 仅「待发货」可取消，否则 40011 并提示当前状态。
- 回补库存（仅 `stock_deducted=1` 的新订单；历史订单跳过，避免凭空加库存）。
- 退回未过期优惠券（`used=0`、清空 `used_at/order_no`）；过期券按规则作废。
- 保留 `order_items`，取消是状态而非删除，明细留作对账。
- 重复取消 → 40011。

### 3. 发货 / 收货

- 状态机：`待发货 → 待收货 → 已完成`，`待发货 → 已取消`；其余迁移一律 40011。
- 所有迁移先 `SELECT ... FOR UPDATE` 锁单，再带 `WHERE status=旧状态` 更新。
- 收货校验订单归属；发货仍为模拟仓库动作（无管理员体系），正式环境应移到内部/管理端接口。

### 4. 优惠券

- 结算只认「属于本人 + 未使用 + 未过期」的券。
- 未达门槛：订单正常创建、`discount=0`、券不核销，返回「满 X 元可用」。
- 领券名额与用户券写入改为原子占位 + 事务回滚，重复领取不会多占名额。
- 用户主动删券只能删自己的未使用券；已使用券保留，避免订单 `user_coupon_id` 悬空。

### 5. 错误码

- `40010` 商品库存不足（消息带商品名）。
- `40011` 订单状态不允许该操作（消息带当前状态）。
- 业务异常现在返回自定义 message，前端 toast 可直接展示。

### 6. 销量口径

**定义（本轮落地）**

- 商品销量 = **有效订单中的商品件数**（`SUM(quantity)`），不是订单数、不是金额。
- 当前系统没有支付环节，订单创建即进入「待发货」，**视为支付成功** → 下单时计入。
- 取消订单回退销量；已完成订单不回退；退款/退货流程暂未实现。
- 粒度：商品级（`products.sales`），用于商品卡/详情的「已售」和销量排序。
- 上线切面：存量订单 `sales_counted=0`，**不回填**，避免与种子销量重复计数；新订单写入 `sales_counted=1`。

**行为**

- 下单：`UPDATE products SET sales = sales + ? WHERE id = ?`，与库存/券/订单在同一事务，任一步失败整单回滚。
- 取消：`UPDATE products SET sales = sales - ? WHERE id = ? AND sales >= ?`，只对 `sales_counted=1` 的单执行；减不动只告警，不阻塞用户取消。
- 幂等：同一 `Idempotency-Key` 重放直接返回原订单，不会二次加销量。
- 并发：两个不同订单同时下单时，各自原子累加，不会丢更新。

**与对账的关系**

- `products.sales` 是**展示用缓存**，含历史种子值（如 1280），不能直接与订单净件数相等。
- 权威事实是 `order_items + orders`；严格对账需要“上线基线快照”（后续接 `product_sales_daily`/数仓时落），本轮先保证增量正确。
- 接入支付后：把计入时点从 `order.created` 移到 `payment.succeeded`，退款走 `refund.succeeded` 回退；`sales_counted` 继续作为防重复标志。

### 7. 阶段 1：Outbox 与消费者

**主链路变化**

- 下单事务里**不再同步删购物车**；只写订单/明细/库存/券/销量 + 一条 `outbox_event: order.created`。
- 取消事务里写 `outbox_event: order.canceled`。
- `outbox_event` 与业务写同库同事务：要么订单和事件都成功，要么都回滚。

**投递与消费**

```
业务事务 COMMIT
  → outbox_event(status=NEW)
  → OutboxRelay 每 1s 领取一批（FOR UPDATE SKIP LOCKED + locked_until 租约）
  → 按 event_type 分发给消费者
  → consume_log(event_id, consumer_name) 幂等去重
  → 全部成功 status=SENT；失败指数退避重试；超过 max-retry 进 DLQ(status=FAILED)
```

**四个消费者**

| 消费者 | 事件 | 做什么 |
|---|---|---|
| `cart-cleanup` | `order.created` | 按下单时命中的 `cartItemIds` 精确删除购物车行，避免误删用户重新加回的商品 |
| `order-notification` | created / canceled | 写一条站内信，失败可重试；`event_id` 唯一防止重复通知 |
| `product-search-index` | created / canceled | 把商品最新价格/销量/库存 upsert 到 `product_search_doc`（未来替换为 ES） |
| `agent-context-warmup` | created / canceled | 预计算用户最近 5 单摘要，写入 `agent_user_context`，客服聊天可直接读缓存 |

**为什么先用 DB 轮询而不是直接上 MQ**

- 不引入外部 broker，本地可运行、可验证，语义与 MQ 一致（至少一次、幂等、重试、DLQ）。
- `outbox_event` 是可审计、可重放的事件台账；Kafka 已按此路径接入，RocketMQ 同理，只需替换 publisher/listener。
- CDC（Debezium）是后续可选方案：消息量大时省掉轮询，但 schema 与表结构耦合，第一版不引入。

**异步清购物车的 UX 兜底**

- 下单成功后前端 `Cart.removeLocal(context.items)` 先本地移除已购商品，**不再立即 `Cart.load()`**，避免把服务端尚未清理的旧数据拉回来。
- 服务端消费者通常在 1s 内完成；若消费者失败，购物车会通过重试补清，同时 DLQ/告警暴露问题。

### 8. 阶段 1.5：Kafka 接入

**模式切换**

```yaml
app:
  outbox:
    mode: ${OUTBOX_MODE:in-process}   # in-process / kafka
```

- `in-process`：默认，不需要 broker；relay 直接调 `OutboxMessageDispatcher`。
- `kafka`：relay 调 `KafkaOutboxPublisher`，等 broker ack 后 `markSent`；消费者由 `@KafkaListener` 触发。

**链路**

```
OutboxRelay
  → KafkaOutboxPublisher.publish()
  → KafkaTemplate.send(record).get(10s)   // acks=all，等 broker ack
  → outbox_event.status=SENT
  → topic: order-events (key=orderNo)
  → KafkaOrderEventListener（group=order-consumers）
  → OutboxMessageDispatcher
  → 4 个消费者 + consume_log 幂等
  → 失败：DefaultErrorHandler 重试 2 次 → order-events.DLT
```

**消息约定**

- key = `orderNo`，保证同一订单进同一分区；
- headers：`event_id`、`event_type`、`trace_id`、`version`；
- 消费失败直接抛异常，交给 Kafka 重试/DLT；`consume_log` 仍然防重复。

**关键配置坑（实测踩过）**

Kafka 要求：

```
delivery.timeout.ms >= linger.ms + request.timeout.ms
```

只设 `delivery.timeout.ms: 30000` 而 `request.timeout.ms` 默认 30000、`linger.ms` 5 时，`KafkaProducer` 构造会直接抛：

```
ConfigException: delivery.timeout.ms should be equal to or larger than linger.ms + request.timeout.ms
```

当前配置已改为 `delivery.timeout.ms: 120000`。

**Boot 4 依赖注意**

Boot 4 把 Kafka 自动配置拆到独立模块，只加 `spring-kafka` 不会创建 `KafkaTemplate` Bean；必须加：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-kafka</artifactId>
</dependency>
```

另外 Boot 4 默认 `KafkaTemplate<?, ?>` 按 `KafkaTemplate<String,String>` 注入会匹配不上，所以 `KafkaOutboxConfig` 显式声明了 String/String 的 `ProducerFactory`、`ConsumerFactory` 和 `KafkaTemplate`。

**本地 broker**

见 [docker-compose.kafka.yml](docker-compose.kafka.yml)。启动：

```bash
docker compose -f docs/docker-compose.kafka.yml up -d
```

本次实测使用的是 Kafka 3.9.0 KRaft（本地 jar 启动），客户端为 `kafka-clients 4.1.2` / `spring-kafka 4.0.8`，协议向后兼容。

### 9. traceId 全链路

**入口**

[TraceIdFilter](src/main/java/com/chx/saleswithagent/Common/TraceIdFilter.java)：

- 读取 `X-Request-Id`；
- 为空或格式非法（只允许 `[A-Za-z0-9._-]{1,64}`）则生成 32 位 UUID；
- 写入 MDC `traceId`，并回写响应头；
- 请求结束 `MDC.remove`；异步 dispatch 也会恢复。

**日志**

```yaml
logging:
  pattern:
    level: "%5p [traceId:%X{traceId:-}]"
```

所有日志行都会带上 `[traceId:...]`。

**事件透传**

```
HTTP 请求（MDC=trace-xxx）
  → OrdersRepository.appendOrderEvent：MDC.get("traceId") 写入 outbox_event.trace_id
  → OutboxRelay：从事件恢复 MDC，publish/retry 日志带 trace
  → KafkaOutboxPublisher：写 Kafka header trace_id
  → KafkaOrderEventListener：从 header 恢复 event.traceId，设置 MDC
  → OutboxMessageDispatcher / 四个消费者：日志带同一个 trace
```

in-process 模式由 relay 和 dispatcher 直接恢复 MDC；Kafka 模式由 listener 恢复。`TraceContext.Scope` 负责保存/恢复原 MDC，避免线程复用串号。

**实测**

| 场景 | 结果 |
|---|---|
| in-process 模式下单，`X-Request-Id: trace-e2e-001` | 响应头回显；`outbox_event.trace_id=trace-e2e-001`；HTTP 日志、relay 消费日志（cat/notification/search/agent）全部带同一 traceId |
| Kafka 模式下单，`X-Request-Id: trace-kafka-001` | 响应头回显；`outbox_event.trace_id=trace-kafka-001`；`kafka published`、`kafka received`、消费者日志全部带同一 traceId |

---

## 四、验收结果（本地 MySQL + 启动应用实测）

| 编号 | 场景 | 结果 |
|---|---|---|
| T1 | 带券下单 | 库存 120→119；券 `used=1` 且写入 `order_no`；`stock_deducted=1`；金额 399-10=389 |
| T2 | 同幂等键重放 | 返回同一 `orderNo`；库存不再变化；订单表仅 1 行 |
| T3 | 同幂等键 2 并发 | 两个请求均 200 且订单号一致；库存只减 1；订单仅 1 行 |
| T4 | 取消无券订单 | 状态已取消；库存 117→118；明细保留 |
| T4b | 重复取消 | 400 `当前状态为「已取消」，不能取消` |
| T5 | 取消带券订单 | 库存 118→119；券 `used=0`、`order_no=NULL`、`used_at=NULL` |
| T6 | 状态机 | 未发货收货→40011；发货→待收货；重复发货→40011；收货→已完成；重复收货/取消→40011 |
| T7 | 20 并发抢 5 件库存 | 5 成功、15 个 40010；最终库存 0；明细 5 条 |
| T8 | 越权 | B 取消/查看 A 订单→40006；B 用 A 地址下单→「收货地址不存在」 |
| T9 | 同一张券 2 并发 | 1 成功、1 个 40005；券只核销一次；库存只减 1 |
| T10 | 未达门槛 / 非法数量 / 不存在商品 | 优惠 0 且券不核销；400「商品数量不合法」；400「商品不存在或已下架」 |
| T11 | 不同用户复用同一幂等键 | B 成功创建自己的订单；B 删 A 的券返回 false |
| T12 | 多商品其中一件库存不足 | 40010，另一件已扣库存被回滚，订单未落库 |
| T-S1 | 下单 qty=2 | 商品 `sales` 0→2，`stock` 20→18，订单 `sales_counted=1` |
| T-S2 | 同幂等键重放 | `sales` 仍为 2，订单仍 1 行 |
| T-S3 | 取消订单 | `sales` 2→0，`stock` 18→20，明细保留 |
| T-S4 | 2 并发下单 qty=1 | 两单均 200，`sales` 精确 +2 |
| T-S5 | 取消其中一单 | `sales` 2→1；重复取消 40011 |
| T-S6 | 模拟历史单（`sales_counted=0`）取消 | `sales` 不回退；库存照常回补 |
| T-S7 | 同商品多行 1+2 | `sales` +3（2→5）；取消后 −3（5→2） |
| T-S8 | 库存不足下单 | 40010，`sales` 不变，订单未落库 |
| T-O1 | 购物车下单（qty=2） | `order.created` SENT；购物车行被消费者清空；4 个消费者各 1 条 `consume_log`；通知 1 条；`product_search_doc` / `agent_user_context` 各 1 行 |
| T-O2 | 同幂等键重放 | 返回同一 `orderNo`；Outbox 事件数不变；通知数不变 |
| T-O3 | 模拟 relay 崩溃（消费者成功、未标 SENT） | 事件 status 重置为 NEW 后重新投递：`consume_log` 命中，通知不重复，最终 status=SENT |
| T-O4 | 取消订单 | `order.canceled` SENT；通知 2 条；商品库存/销量恢复；`product_search_doc` 同步；AI 上下文显示「已取消」 |
| T-K1 | Kafka 模式下单（qty=1） | `kafka published` + `kafka received`；outbox SENT；4 条 `consume_log`；通知 1 条；消费者全部执行 |
| T-K2 | in-process 模式回归 | 不连 broker；outbox SENT；4 条 `consume_log`；通知 1 条 |
| T-K3 | delivery.timeout 配置错误 | producer 构造报 `ConfigException`，outbox 按 5/10/20/40s 重试；修正后重试成功并 SENT |
| T-T1 | in-process + `X-Request-Id: trace-e2e-001` | 响应头回显；`outbox_event.trace_id=trace-e2e-001`；HTTP/relay/消费者日志同一 traceId |
| T-T2 | Kafka + `X-Request-Id: trace-kafka-001` | 响应头回显；`outbox_event.trace_id=trace-kafka-001`；`kafka published`/`kafka received`/消费者日志同一 traceId |

测试数据（测试用户、地址、券、压测商品、销量测试商品、Outbox 事件/消费记录/通知/索引投影/AI 上下文、订单、Kafka 测试数据、traceId 测试数据）已清理；既有用户订单与事件未触碰，商品 1/72 库存与模板 `claimed_count` 已还原。

---

## 五、影响面与兼容性

- **前端**：仅一处改动——下单成功后 `Cart.removeLocal(context.items)` 本地乐观移除已购商品，避免异步清购物车期间把旧数据拉回来；接口契约、字段、路由不变。`api.js` 早已生成并复用 `Idempotency-Key`。
- **接口契约**：请求/响应字段不变；`OrdersVO` 未新增字段；取消订单返回的 `items` 不再为空（明细保留），前端列表/详情可正常渲染。
- **历史数据**：旧订单 `stock_deducted=0`、`sales_counted=0`，取消时不回补库存、不回退销量；旧的券已被删除，退回语句影响 0 行，不会报错。
- **销量语义**：`products.sales` 含历史种子值，仅保证上线后的增量正确；严格对账需要基线快照（见第六节）。
- **阶段 1 一致性**：购物车、通知、索引、AI 上下文改为最终一致；下单接口不再等待这些副作用。消费者失败会重试/进 DLQ，不会回滚已提交的订单。
- **工作区已有未提交改动**（`Agent/AgentController/InternalController.java`、`Agent/AgentService/ProductSearchService.java`、`Service/Impl/ProductsServiceImpl.java`）非本轮产生，未触碰。

---

## 六、仍未做（下一阶段）

1. **RocketMQ / CDC / topic 治理**：Kafka 已接入；补 RocketMQ 适配器、Debezium CDC、topic 的 IaC/Schema Registry/ACL。
2. **Kafka DLT 与归档**：DLT 重放脚本/控制台、`outbox_event` / `consume_log` 定期归档、DLT 告警。
3. **可观测性补强**：消费者积压/P99/失败率面板与告警、`/actuator/metrics` 鉴权后暴露、OpenTelemetry（traceId 已有，下一步接 span/指标）。
4. **通知/索引/AI 的读取端**：通知 API/UI、搜索切到 `product_search_doc` 或 ES、`SupportService` 读取 `agent_user_context` 缓存；AI 向量化仍在 Python 侧。
5. **支付/超时取消**：秒杀 Step 1 已增加订单「待支付」状态、支付字段与支付成功/迟到回调（见第九节）；普通订单支付化、15 分钟超时关单任务、支付成功事件/销量口径迁移仍未完成。
6. **退款/日粒度销量与对账**：退款流程与销量回退、`product_sales_daily` 聚合、上线基线快照与定时对账。
7. **Flyway/Liquibase**：当前为幂等 SQL 脚本，后续应纳入版本化迁移。
8. **发货接口权限**：`ship` 目前任何登录用户可调，正式环境需管理员/内部服务鉴权。
9. **支付密码校验**：现有登录未校验密码（与本轮无关，但属于安全阻塞项）。

---

## 七、复跑方式

```bash
# 1) 执行迁移（幂等，可重复执行）
mysql -u root -p saleswithagent < docs/sql/stage0_hardening.sql
mysql -u root -p saleswithagent < docs/sql/sales_metric.sql
mysql -u root -p saleswithagent < docs/sql/stage1_outbox.sql
mysql -u root -p saleswithagent < docs/sql/seckill_step1_schema.sql

# 2) 本地 Kafka（可选，Kafka 模式需要）
docker compose -f docs/docker-compose.kafka.yml up -d

# 3) 启动
# 默认 in-process，不需要 broker
./mvnw spring-boot:run
# Kafka 模式
OUTBOX_MODE=kafka ./mvnw spring-boot:run
# Windows PowerShell:
# $env:OUTBOX_MODE='kafka'; .\mvnw.cmd spring-boot:run

# 4) 验收：参考第四节的 T1~T12、T-S1~T-S8、T-O1~T-O4、T-K1~T-K3
#    下单请求头：Idempotency-Key: <uuid>
#    事件链路检查：
#      SELECT event_type,status,retry_count,last_error FROM outbox_event ORDER BY id DESC LIMIT 10;
#      SELECT * FROM consume_log ORDER BY consumed_at DESC LIMIT 10;
#      SELECT * FROM user_notifications ORDER BY id DESC LIMIT 5;
```

---

## 八、Repository 重复代码提取（2026-12-15）

> 本轮只改 `Repository` 包，Controller / Service / 接口契约 / SQL 表结构不变；保留原有注解（`@Repository`、`@Slf4j`、`@Transactional`、`@Resource` 等）和中文块注释风格。

### 现状盘点

| 位置 | 重复代码 | 本轮处理 |
|---|---|---|
| `Repository/ProductsRepository.java` | 列表、分页、秒杀、详情四处重复手写 `ProductsVO` 行映射 | 提取 `toProductsVO(ResultSet)` 公共映射，秒杀/详情只补各自额外字段 |
| `Repository/CouponsRepository.java` | 领取回显、我的券、按 id 查询三处重复 `user_coupons + coupon_templates` 查询字段与 `UserCouponsVO` 映射 | 提取 `USER_COUPON_SELECT` 公共查询片段和 `toUserCouponsVO(ResultSet)` |
| `Repository/LoginRepository.java` | 注册/登录重复 `SELECT EXISTS` 判手机号；注册/登录/当前用户三处重复 `LoginVO` 映射 | 提取 `toLoginVO(ResultSet)` 和 `findUserByPhone(...)`；登录回显同时带出 `phone` |
| `Repository/SupportRepository.java` | 用户消息与助手回复落库逻辑相同；消息列表重复写 `SELECT` 列清单 | 提取 `saveMessage(...)`，`sendMessage`/`insertReply` 复用；`getMessages` 复用 `MESSAGE_SQL` |
| `Repository/OrdersRepository.java` | 取消/发货/收货重复「锁单 → 判空 → 校验状态 → 条件 UPDATE → 判影响行」；两处重复拼接 `IN (?,?)` 占位符 | 提取 `lockOrderForTransition(...)`、`updateOrderStatus(...)`、`placeholders(int)` |

### 行为与验证

- 公开方法签名、`@Transactional` 边界、异常码与提示文案、SQL 语义均保持不变；取消订单仍先锁单再校验状态，补偿顺序不变。
- 唯一可见差异：`login` 返回的 `login.phone` 由原来的 `null` 变为当前手机号（`LoginVO` 本就包含该字段，与原查询字段补齐）。
- 阻塞项：本机 Maven wrapper 无法写入 `C:/Users/aswe/.m2/repository/.locks`（沙箱限制），未能跑完整 `mvnw compile`；已用 JDK 25 `javac` 对 5 个改动文件针对 `target/classes` + 本地依赖 jar 编译通过（exit 0）。

---

## 九、秒杀 Step 1：建表 + 订单“待支付”/支付回调前置（2026-12-20）

> 对应秒杀落地顺序第 1 步。本轮只做**表结构、订单状态与支付回调前置**；当时 Lua/Stream、秒杀落单消费者、活动结束/超时/取消释放、卡住清扫与对账、前端轮询均未实现（后续见第十/十一/十二节）。

### 1. 数据库（`docs/sql/seckill_step1_schema.sql`，幂等）

**新增 6 张表**

| 表 | 作用 | 关键约束 |
|---|---|---|
| `seckill_activity` | 秒杀活动 | `status`(0未开始/1进行中/2已结束)、`frozen`(0/1)；窗口索引 `(status,start_at)`、`(status,end_at)` |
| `seckill_activity_product` | 活动商品/库存单元 | `seckill_price`、`carve_stock`（当前划出净额）、`per_user_limit`、`version`；唯一 `(activity_id,product_id)` |
| `seckill_qualification` | 资格/尝试记录 | 状态 0处理中/1已成单/2失败/3已释放/4已退款；`active_flag` 生成列（status∈0,1,4 时为1，否则 NULL）+ 唯一 `(activity_id,product_id,user_id,active_flag)` 保证同活动商品同用户最多一个有效资格 |
| `seckill_stock_ledger` | 库存 append-only 台账 | `idem_key` 唯一；`product_delta` / `carve_delta` 记录对商品库存/活动划出净额的有符号影响 |
| `seckill_admin_audit` | 管理操作审计 | `request_id` 唯一 |
| `seckill_reconcile_diff` | 对账差异证据 | `status` OPEN/FIXED |

**`orders` 增量**

- `order_type` TINYINT NOT NULL DEFAULT 0（0 普通单，1 秒杀单）
- `seckill_qualification_id` CHAR(36) NULL + 唯一索引 `uk_orders_seckill_qualification`（一张资格最多一张订单）
- `pay_expire_at` DATETIME(3) NULL（待支付截止时间）
- `paid_at` DATETIME(3) NULL（支付成功时间，回调幂等）
- `payment_no` VARCHAR(64) NULL + 唯一索引 `uk_orders_payment_no`（支付流水号幂等/对账；本次为回调契约新增，原表结构设计未列）
- 索引 `idx_orders_seckill_timeout (order_type,status,pay_expire_at)`（后续超时关单扫描用）
- 脚本可重复执行，自检输出 `SECKILL_STEP1_SCHEMA_OK`。

### 2. Java 改动与旧代码的关联

| 文件 | 改动 / 关联 |
|---|---|
| `Entity/OrdersEntity.java` | 增加 `orderType`、`seckillQualificationId`、`payExpireAt`、`paidAt`、`paymentNo`，对应 `orders` 新列 |
| `VO/OrdersVO.java` | 增加 `orderType`、`payExpireAt`、`paidAt` 供后续订单列表展示待支付倒计时；不影响既有字段 |
| `Repository/OrdersRepository.java` | `ORDER_COLUMNS`、`mapOrder` 接入新列；新增 `STATUS_PENDING_PAYMENT` 与 `ORDER_TYPE_*` 常量。新增 `confirmSeckillPayment`：复用现有 `lockOrder(... FOR UPDATE)`、`OrderLine`、`loadOrderLines`、`increaseSales`、`sales_counted` 语义，完成 待支付→待发货 的 CAS 入账。`cancelOrders` 增加秒杀单保护，避免普通取消误按 products.stock/销量回退（秒杀释放由后续步骤处理）。`loadOrderLines` 补选 `product_name`，让支付入账时的下架提示可读 |
| `Service/SeckillPaymentService.java` / `Impl/SeckillPaymentServiceImpl.java` | 回调参数归一与校验（订单号/流水号长度、result 只支持 SUCCESS/FAILED、SUCCESS 必填 paidAt），事务内委托 `OrdersRepository.confirmSeckillPayment` |
| `DTO/SeckillPaymentCallbackDTO.java` | 回调请求：`orderNo`、`paymentNo`、`paidAt`、`result` |
| `VO/SeckillPaymentCallbackVO.java` | 回调结果：`outcome`、`accepted`、`orderStatus`、`message`；outcome 常量 PAID / ALREADY_PAID / PAYMENT_FAILED_ACK / LATE_PAYMENT_REFUND |
| `Controller/SeckillPaymentController.java` | 新入口 `POST /api/payments/seckill/callback`，校验 Header `X-Payment-Token`；正式接支付渠道时替换为渠道签名验签 |
| `Config/WebMvcConfig.java` | JWT 拦截器排除 `/api/payments/seckill/callback`，其余 `/api/**` 规则不变 |
| `application.yaml` | 新增 `app.payment.callback-token`（环境变量 `PAYMENT_CALLBACK_TOKEN`，本地默认 dev token） |

### 3. 支付回调契约

请求：`POST /api/payments/seckill/callback`，Header `X-Payment-Token: <token>`，JSON：

```json
{"orderNo":"SG...","paymentNo":"PAY...","paidAt":"2026-12-20T13:30:00","result":"SUCCESS"}
```

处理（`OrdersRepository.confirmSeckillPayment` 在一个事务内）：

1. `SELECT ... FROM orders WHERE order_no=? FOR UPDATE`，与后续超时/结束关单共用同一订单行锁。
2. 非 `order_type=1` → 400「非秒杀订单不支持该支付回调」。
3. 已有 `paid_at/payment_no`：同流水号幂等返回 `ALREADY_PAID`，不重复计销量；不同流水号 → 400 拒绝重复入账。
4. `result=FAILED`：返回 `PAYMENT_FAILED_ACK`，订单保持待支付。
5. 订单为 `已取消`（关单 CAS 先赢）→ 返回 `LATE_PAYMENT_REFUND`、`accepted=false`，不改订单/销量/库存；记录 warn 日志，支付侧按失败交易退款（当前工程无真实退款渠道，退款执行不在本轮）。
6. 订单为 `待支付`：校验流水号未被其他订单使用；执行 `UPDATE orders SET status='待发货', paid_at=?, payment_no=?, sales_counted=1 WHERE id=? AND status='待支付' AND sales_counted=0`；同事务内调用现有 `increaseSales(loadOrderLines(...))`，即 `products.sales += 件数`。任何一步失败回滚。

> 与旧逻辑的边界：普通订单仍在下单事务内直接待发货并计销量（`addOrders` 未改）；秒杀订单由后续落单消费者插入时置 `status='待支付', sales_counted=0`，支付成功才由本回调计销量。两张路径共用 `sales_counted` 防重标志。

### 4. 实测（本地 MySQL 8.0.45 + 启动应用）

- SQL 脚本执行两次：第一次 `SECKILL_STEP1_SCHEMA_OK`；第二次全部输出“已存在，跳过”并仍为 `SECKILL_STEP1_SCHEMA_OK`。
- 本机 Maven 仍受 `.m2` 锁与 `target/classes` 写权限限制；使用 `MAVEN_OPTS=-Daether.syncContext.named.factory=noop` + `dependency:build-classpath` 生成依赖清单，JDK 25 `javac --release 21` 编译全部源码 exit 0；用 `build/classes` + `target/classes` + 依赖启动应用成功。
- 临时测试订单（已清理，商品 1 销量 8939 已还原）结果：
  - 错 token → HTTP 401 `支付回调鉴权失败`
  - 待支付秒杀单 SUCCESS → HTTP 200 `PAID`；订单转待发货、`sales_counted=1`、写入 `payment_no/paid_at`；商品 1 销量 8939→8940
  - 同流水号重复回调 → `ALREADY_PAID`，销量仍 8940（不重复）
  - 不同流水号回调已支付订单 → HTTP 400 拒绝
  - 已取消秒杀单 SUCCESS → HTTP 200 `LATE_PAYMENT_REFUND`、`accepted=false`；订单仍已取消、`payment_no` 为空、销量不变
  - 待支付秒杀单 FAILED → `PAYMENT_FAILED_ACK`，订单保持待支付
  - 普通订单 SUCCESS → HTTP 400 非秒杀订单
  - SUCCESS 缺 `paidAt` → HTTP 400
- 普通订单流程、前端订单展示未在本轮改动；订单列表/详情接口新增返回 `orderType/payExpireAt/paidAt` 字段（加法变更）。

### 5. 本轮未做 / 下一步

1. ~~秒杀落单消费者：创建 `待支付` 秒杀单（`sales_counted=0`、`pay_expire_at=落单+15min`）及资格状态联动。~~ 已完成，见第十节。
2. ~~Lua 库存/槽位/Stream + 中继 + Kafka 消费（原设计第 2 步）。~~ 已完成，见第十一节。
3. ~~活动结束、15 分钟超时、取消三条释放路径与台账（原设计第 3 步）；届时可调用同一订单行锁 + `STATUS_CANCELED`，本轮的 `LATE_PAYMENT_REFUND` 分支即生效。~~ 已完成，见第十二节。
4. 卡住清扫、对账、冻结/解冻、管理接口（原设计第 4 步）。
5. 前端「待支付」展示、支付倒计时与轮询（原设计第 5 步）。
6. 真实支付渠道签名验签/防重放，以及迟到支付的退款执行；当前回调 token 仅为前置契约。

---

## 十、秒杀 Step 2a：落单消费者（2026-12-20）

> 对应第九节「本轮未做」第 1 项：消费秒杀资格事件，幂等创建 `待支付` 秒杀单（`sales_counted=0`、`pay_expire_at=落单时间+15 分钟`）并联动资格。本轮未接 Lua/Redis 槽位/Stream 中继（无生产者），也未能做真实 Kafka broker 端到端测试；验证使用 Spring Boot harness 直接调用落单服务。

### 1. 新增文件

| 文件 | 作用 / 与旧代码关联 |
|---|---|
| `DTO/SeckillQualifiedEvent.java` | 秒杀资格事件消息体：`qualificationId`、`activityId`、`productId`、`userId`、`acceptedAt`（审计用字符串）、`addressId`；对应 Kafka topic `seckill.qualified.v1`（key = qualificationId） |
| `Listener/SeckillQualifiedConsumer.java` | `@KafkaListener`（groupId `seckill-order-consumer`，containerFactory `seckillKafkaListenerContainerFactory`）；只在 `app.outbox.mode=kafka` 时启用，解析 JSON、校验 key 与 qualificationId 一致、恢复 `trace_id` MDC 后调用落单服务；异常交给 Kafka 错误处理重试/DLT |
| `Config/SeckillKafkaConfig.java` | 也只在 Kafka 模式生效：新增秒杀 topic/DLT topic、秒杀消费者专用 retry（3 次，退避 1s/2s/4s，仍失败发 `seckill.qualified.dlq.v1`），复用既有 `ConsumerFactory`/`KafkaTemplate`；不新声明 CommonErrorHandler Bean，避免与 Outbox 的 error handler 同类型歧义 |
| `Service/SeckillOrderService.java` + `Impl/SeckillOrderServiceImpl.java` | 落单编排 + `@Transactional`：先幂等查订单/资格 → 查活动商品与时间窗 → 活动结束则失败释放 → 校验地址归属并做 AddressVO 快照 → 查商品名称/规格 → 调 `OrdersRepository.createSeckillPendingOrder` → 写已成单资格 |
| `Repository/SeckillOrderRepository.java` | 秒杀活动/商品/资格/台账 SQL：`findQualification`、`findActivityProduct`、`findProduct`、`insertOrderedQualification`、`insertFailedQualification`、`releaseOneToProductStock`（写 `RELEASE_PRODUCT` 台账、`products.stock +1`、`seckill_activity_product.carve_stock -1`，台账 `idem_key=QUAL:<id>:RELEASE` 幂等） |

### 2. `OrdersRepository` 增量

- 新增 `SECKILL_PAY_TIMEOUT_MINUTES = 15` 和 `createSeckillPendingOrder(qualificationId, userId, productId, productName, spec, seckillPrice, addressJson)`：
  - 沿用原 `newOrderNo()`（SG+时间+随机，冲突重试 3 次）、`ORDER_NO_MAX_RETRY`、`pending` 常量与 `ORDER_TYPE_SECKILL`；
  - 插入 `orders`：`status='待支付'`、`order_type=1`、`seckill_qualification_id=qualificationId`、`pay_expire_at=DATE_ADD(NOW(), INTERVAL 15 MINUTE)`、`created_at=NOW()`（落单时间与截止时间同一语句 NOW），`item_amount=pay_amount=seckillPrice`、`ship_fee=0`、`discount=0`、`address_snapshot=addressJson`、`user_coupon_id=NULL`、`stock_deducted=0`、`sales_counted=0`、`idempotency_key=qualificationId`；
  - 插入 `order_items`：`quantity=1`、`price=seckillPrice`、`product_name/products.spec` 快照；
  - 幂等：`uk_orders_seckill_qualification` / `uk_orders_idempotency` 冲突时用 `findOrderNoBySeckillQualificationId(qualificationId, true)` 锁定读返回已有订单（`SeckillOrderCreation.created=false`），不重复插明细；订单号冲突换号重试。
  - 不扣 `products.stock`、不计销量、不写普通 `order.created` Outbox 事件（避免误触发普通订单通知/清购物车/索引消费者）。
- 新增 `findOrderNoBySeckillQualificationId(qualificationId)` 供落单服务幂等快路径。
- 原有 `addOrders`/`cancelOrders`/`confirmSeckillPayment` 逻辑未改。

### 3. 落单消费者行为契约

1. **幂等**：已有订单（按 `seckill_qualification_id`）直接返回；已有资格行（任意状态）跳过重复/迟到消息。
2. **活动结束**：活动 `status=2` 或服务端当前时间 `>= end_at`（即使生命周期任务未改 status）→ 资格记为 `status=2, reason_code=ACTIVITY_ENDED`，按台账幂等键把 1 件库存退回 `products.stock` 并减 `carve_stock`，不落订单；重复消息不会二次释放（第二次看到资格已存在即跳过）。
3. **活动进行/未结束**：`frozen` 不影响在途消费者（只停新提交）；校验 `addressId` 属于该 userId，地址序列化为 `AddressVO` 快照。
4. **正常落单**：订单 `待支付`、`sales_counted=0`、`pay_expire_at=created_at+15min`；同事务写 `seckill_qualification(status=1, order_no=...)`。
5. **失败**：异常回滚并抛给 Kafka；由秒杀消费者错误处理器重试 3 次（1s/2s/4s）后进 DLT；临时失败不会留下订单/资格半成品。若仍卡住，属后续步骤的卡住清扫/对账范围（本轮未做）。

### 4. 配置（`application.yaml`）

```yaml
app:
  seckill:
    qualified-topic: ${SECKILL_QUALIFIED_TOPIC:seckill.qualified.v1}
    qualified-dlt-topic: ${SECKILL_QUALIFIED_DLT_TOPIC:seckill.qualified.dlq.v1}
    consumer-group: ${SECKILL_CONSUMER_GROUP:seckill-order-consumer}
```

> 监听容器仅在 `app.outbox.mode=kafka` 时启动（与已有 Kafka 配置/工厂一致）；默认 `in-process` 本地启动不会连接 Kafka。等后续 Lua/Stream 中继接入 Kafka 后，该消费者即可直接消费 `seckill.qualified.v1`。

### 5. 实测（本地 MySQL 8.0.45 + 临时 Spring harness）

Maven 仍受沙箱限制；使用 `MAVEN_OPTS=-Daether.syncContext.named.factory=noop` 生成依赖清单，`javac --release 21 -parameters` 编译全部源码 exit 0。用临时 harness 启动 Spring 上下文直接调用 `SeckillOrderService`（不依赖 Kafka broker），临时数据已清理、商品库存/销量已还原：

- 有效活动（status=1，未到结束时间）事件：
  - 落单 1 条订单：`status=待支付`、`order_type=1`、`item_amount/pay_amount=9.90`、`stock_deducted=0`、`sales_counted=0`、`idempotency_key=seckill_qualification_id=qualificationId`；
  - `created_at=2026-12-20 15:50:40`、`pay_expire_at=2026-12-20 16:05:40`，`TIMESTAMPDIFF(SECOND,created_at,pay_expire_at)=900`；
  - `address_snapshot` 为该用户地址 JSON；`order_items`：product 1、名称/规格快照、price=9.90、quantity=1；
  - `seckill_qualification`：status=1、order_no 关联、active_flag=1；product 1 stock=379/sales=8939 不变（未扣商品库存/未计销量）；
  - 同一事件重复投递：无新订单、无变化。
- 已到结束时间的活动（status=1 但 `end_at` 已过）事件：
  - 无订单；资格 status=2、reason_code=ACTIVITY_ENDED；
  - 台账新增一条 `RELEASE_PRODUCT`：product_delta=1、carve_delta=-1、idem_key=`QUAL:<id>:RELEASE`；
  - `products.stock` 688→689，`seckill_activity_product.carve_stock` 5→4；
  - 重复投递：不再二次释放。
- 未做真实 Kafka broker 端到端验证（本机未启动 broker；监听器与 topic/DLT/重试配置已编译，待 Lua/Stream 中继完成后联调）。

### 6. 本轮未做 / 下一步

1. ~~Lua 预扣 + Redis 用户槽位 + Stream 中继 + Kafka 生产者（当前 `seckill.qualified.v1` 无生产者，消费者未在真实 Kafka 模式联调）。~~ 已实现，见第十一节（Redis/Kafka 运行时待环境联调）。
2. ~~活动进行中的系统失败释放回活动池（需同步 Redis 池，留给释放路径步骤）；当前消费者对这类异常依赖 Kafka 重试/DLT 与后续卡住清扫/对账。~~ 已完成，见第十二节。
3. ~~活动结束/15 分钟超时/用户取消的统一释放任务（订单状态 CAS 已预留 `已取消` 与支付回调迟到分支）。~~ 已完成，见第十二节。
4. 结果查询/提交接口、前端待支付展示与轮询。
5. `RESERVE` 类台账事件、Redis 槽位更新、Outbox 秒杀订单通知/索引事件仍未实现。
6. 真正 Kafka 模式下启动验证（涉及 topic 创建、消费组、DLT 重试、并发分区）需在有 broker 的环境补测。

---

## 十一、秒杀 Step 2b：Lua 受理 + Redis 用户槽位 + Stream 中继 + Kafka 生产者（2026-12-20）

> 补齐第十节剩余链路：提交抢购 → Lua 原子预扣 → Redis Stream → 中继转发 Kafka `seckill.qualified.v1` → 落单消费者（第十节）。本轮实现了受理接口、槽位投影更新、Stream 中继与 Kafka 生产者；**本机没有 Redis（6379 未监听、无 redis-cli）也没有 Kafka broker，未做真实运行时联调**，只完成了全量编译、Spring 上下文启动和“Redis 不可用时失败关闭”验证。

### 1. 新增/修改文件

| 文件 | 作用 / 与旧代码关联 |
|---|---|
| `Common/SeckillRedisKeys.java` | 秒杀 Redis 键约定；同一活动全部键使用 hash tag `{a<activityId>}`，保证 Cluster 同 slot；含槽位前缀 `P|`/`S|`、state hash 字段名 |
| `src/main/resources/redis/seckill_accept.lua` | 受理 Lua：校验 state hash（status/frozen/startAtMs/endAtMs）→ 校验时间窗、用户槽位、库存 → 原子 DECR 库存 + 写槽位 + ZADD inflight + XADD Stream |
| `src/main/resources/redis/seckill_slot_ordered.lua` | 落单后投影：`P|qualId` → `S|orderNo`（保留原 TTL）+ ZREM inflight |
| `src/main/resources/redis/seckill_slot_clear.lua` | 终态失败/释放后投影：删除匹配的 `P|qualId` 或 `S|orderNo` 槽位 + ZREM inflight（第十二节扩展） |
| `Repository/SeckillRedisRepository.java` | 封装 `StringRedisTemplate` + `DefaultRedisScript`：`accept`、`markOrdered`、`clearProcessingSlot`（第十二节扩展 `clearSlot`、`returnToPool`、`drainActivityPool`）；使用项目现有 Redis 连接配置（与 JWT 黑名单同一个 Redis） |
| `DTO/SeckillSubmitDTO.java` / `VO/SeckillSubmitVO.java` | 提交请求（`addressId`）与响应（state/message/qualificationId/orderNo/payExpireAt/reason） |
| `Service/SeckillAdmissionService.java` + `Impl/SeckillAdmissionServiceImpl.java` | 提交受理：校验参数与地址归属 → 生成 UUID 资格 id → 调 Lua → 解释返回码；Redis 异常按 `SYSTEM_BUSY` 返回；`EXISTING_SUCCESS` 时用 `OrdersRepository.getOrderById` 补 `payExpireAt`/qualificationId |
| `Controller/SeckillController.java` | 新增登录态接口 `POST /api/seckill/activities/{activityId}/products/{productId}/orders`，Body `{"addressId":...}`；`/api/**` 仍走 JWT 拦截器，未登录由鉴权层处理 |
| `Repository/SeckillOrderRepository.java` | 增加 `listActivityProductRefs()`：中继用 `seckill_activity_product` 作为 Stream 目录发现流键，不新增目录表/键 |
| `Mq/SeckillStreamRelay.java` | 新增 Redis Stream → Kafka 中继（见下） |
| `Service/Impl/SeckillOrderServiceImpl.java` | 落单成功/重复命中后，通过 `TransactionSynchronization.afterCommit` 尽力更新 Redis 槽位投影；活动结束在途失败改为委托 `SeckillReleaseService`（第十二节）统一释放 |
| `application.yaml` | 新增 `app.seckill.relay-group/relay-batch-size/relay-pending-idle-ms/relay-delay-ms/relay-initial-delay-ms` 配置，均带默认值 |

### 2. Redis 键契约与初始化要求

```
sk:{a<id>}:state                      HASH   status / frozen / startAtMs / endAtMs
sk:{a<id>}:p:<pid>:stock              STRING 活动池可抢库存
sk:{a<id>}:p:<pid>:u:<userId>         STRING P|<qualId> 或 S|<orderNo>（TTL = endAtMs + 1 天）
sk:{a<id>}:p:<pid>:stream             STREAM 受理事件
sk:{a<id>}:p:<pid>:inflight           ZSET   qualificationId -> acceptedAtMs
sk:{a<id>}:p:<pid>:rel:<qualId>       STRING 释放幂等标记（第十二节已用于回活动池投影）
sk:{a<id>}:p:<pid>:end-return         STRING 活动结束回收数量 marker（第十二节新增，持久保存供 DB 重试）
```

- `startAtMs` / `endAtMs` 必须写 Unix 毫秒时间戳；`status`: 0 未开始/1 进行中/2 已结束；`frozen`: 0/1。
- Lua 使用 Redis `TIME` 计算当前毫秒，避免多应用节点时钟漂移；槽位 TTL 在脚本里按 `endAtMs + 86400000` 设置。
- **目前还没有活动创建/预热的接口来初始化 state/stock**（属于管理接口/对账阶段）；在补齐前 Redis 里没有 state/stock 时 Lua 返回 `SYSTEM_BUSY`（失败关闭）。

初始化示例（手工联调，非代码自动完成）：
```bash
HSET sk:{a1}:state status 1 frozen 0 startAtMs <毫秒> endAtMs <毫秒>
SET  sk:{a1}:p:1:stock 10
```

### 3. 受理返回码与接口状态

| Lua 返回 | 提交接口 `state` | `reason` / 文案 |
|---|---|---|
| `ACCEPTED\|qualId\|acceptedAtMs` | `PROCESSING` | message「已受理，处理中」，返回 qualificationId |
| `EXISTING_SUCCESS\|orderNo` | `SUCCESS` + `existingOrder=true` | message「您已抢购过该商品，已有成功订单，请勿重复抢购」，返回 orderNo/payExpireAt/orderStatus；前端展示「已抢购过」和原订单，不再提示「抢购成功」 |
| `DUPLICATE_CLICK` | `DUPLICATE_CLICK` | 「请勿重复点击」 |
| `FROZEN` | `FAILED` | `FROZEN` /「活动已停止」 |
| `NOT_STARTED` | `FAILED` | `NOT_STARTED` /「活动未开始」 |
| `ENDED` | `FAILED` | `ENDED` /「活动已结束」 |
| `SOLD_OUT` | `FAILED` | `SOLD_OUT` /「已售罄」 |
| `SYSTEM_BUSY`/Redis 异常/缺 state/stock | `FAILED` | `SYSTEM_BUSY` /「系统繁忙」 |

Lua 判定顺序（与定稿一致）：state 缺失 → `SYSTEM_BUSY`；`frozen=1` → `FROZEN`；未到开始时间 → `NOT_STARTED`；`status=2` 或到达 `endAtMs` → `ENDED`；用户槽位 `P|` → `DUPLICATE_CLICK`、`S|` → `EXISTING_SUCCESS`；库存 ≤0 → `SOLD_OUT`；然后原子执行 DECR 库存 + SET 槽位 + PEXPIREAT + ZADD inflight + XADD Stream。未登录由 JWT 拦截器处理，不进入 Lua；addressId 参数/归属校验在 Lua 前（不属于六类失败文案）。

### 4. Stream 中继与 Kafka 生产者

`Mq/SeckillStreamRelay.java`（`@ConditionalOnProperty(app.outbox.mode=kafka)`，`@Scheduled`）：

- **流发现**：每轮从 `seckill_activity_product` 拿 `(activityId, productId)` 列表，计算 `sk:{a<id>}:p:<pid>:stream`；不依赖额外目录键。
- **消费组**：组名 `relay`（`app.seckill.relay-group`）；用 `XGROUP CREATE <stream> relay 0 MKSTREAM` 初始化（已存在 BUSYGROUP 忽略）；每个实例消费者名 `seckill-relay-<uuid>`。
- **pending 重投**：先 `XPENDING`（按 `relay-pending-idle-ms` 过滤空闲消息）再 `XCLAIM` 认领，随后 `XREADGROUP ... >` 读新消息；Kafka 发送失败不 ack，保留 pending 等待 min-idle 后重领；Kafka ack 后才 `XACK`。
- **Kafka 投递**：ProducerRecord key=`qualificationId`，value 为事件 JSON（`qualificationId/activityId/productId/userId/acceptedAt/addressId`）；复用 `KafkaOutboxConfig` 的 `KafkaTemplate<String,String>` 与 producer 配置（acks=all、enable.idempotence=true，`app.outbox.publish-timeout-seconds` 超时）；等待 `send().get(timeout)` broker ack；写 `trace_id`、`event_id`、`event_type`、`version` 头（沿用 `KafkaEventHeaders`）。
- **毒消息**：流字段缺失/非数字/非正数 → 包装成 JSON（error/streamKey/recordId/fields）投递到 DLT `seckill.qualified.dlq.v1`，成功后 XACK，不阻塞消费组；DLT 也失败则保留 pending。
- **指标**：`seckill.relay.forwarded`、`seckill.relay.failed`、`seckill.relay.dlt` 计数器（MeterRegistry）。
- 中继与消费者都只在 `app.outbox.mode=kafka` 时启用；默认 `in-process` 下不连 Redis/Kafka。

### 5. 与落单消费者的衔接

- 受理成功后 Lua 已写用户槽位 `P|qualId`、inflight ZSET、Stream 事件；`SeckillStreamRelay` 转发 Kafka 后，第十节 `SeckillQualifiedConsumer` → `SeckillOrderServiceImpl` 幂等落待支付订单。
- `SeckillOrderServiceImpl` 新增 `SeckillRedisRepository` 依赖：
  - 新落单成功 / 重复消息命中已有订单或已成单资格：事务提交后（`afterCommit`）调用 `markOrdered`，把槽位从 `P|qualId` 更新为 `S|orderNo`，并 ZREM inflight；
  - 活动已结束判失败、或命中的资格已是失败/已释放终态：事务提交后调用 `clearProcessingSlot`，删除匹配的 `P|qualId` 并 ZREM inflight；
  - 投影更新失败只 `WARN` 不回滚已提交的 DB 订单/资格（DB 权威，后续对账修复）。
- 这样重复提交时 Lua 能读到 `S|orderNo` 返回 `EXISTING_SUCCESS`，满足“已有成功订单直接展示已有成功结果”。

### 6. 实测/阻塞项

- 全量源码 `javac --release 21 -parameters` 编译 exit 0（Maven 仍受本机 `.m2` 锁与 `target/classes` 写权限限制）。
- 用临时 Spring 上下文（非 Web、in-process 模式）启动：`SeckillRedisRepository` 的 Lua 资源加载成功、Bean 装配成功；调用受理服务但本机 Redis 6379 未启动时，正确返回 `state=FAILED, reason=SYSTEM_BUSY, message=系统繁忙`（并记录 RedisConnectionException 日志，未抛到接口外）。
- **未能验证**：真实 Redis 上 Lua 的原子性/返回码/槽位 TTL/inflight；Redis Stream 中继的 XGROUP/XREADGROUP/XCLAIM/XACK；Kafka producer → topic → 消费者的端到端；Kafka 失败 pending 重投与 DLT 路径。阻塞原因：本机无 Redis server/redis-cli（6379 未监听）且未启动 Kafka broker。后续有环境后按：初始化活动 DB + Redis state/stock → 调受理接口 → 观察 Stream 消费组 `relay`、Kafka topic、订单表/资格表/槽位 `S|orderNo` 的链路补测。
- 尚未实现：活动创建/预热与管理接口；冻结/结束/freeze 状态在 Redis 的同步（活动结束任务会通过回收 Lua 把 state.status 置 2）；结果查询接口与前端轮询；卡住清扫/对账/解冻；`RESERVE` 台账；对槽位/释放投影失败的自动修复；指标告警面板。统一释放路径已在第十二节实现；活动创建/管理/清扫/对账见第十四节；订单列表/详情待支付展示见第十五节；秒杀提交结果查询/轮询仍未实现。

---

## 十二、秒杀 Step 3：统一释放（系统失败回池 / 超时 / 取消 / 活动结束）（2026-12-20）

> 对应落单消费者小节“本轮未做”中的第 2、3 项。目标：所有“释放 1 件库存”的路径收敛到一套规则——活动进行中回活动池，活动结束（含已到 `end_at`）一律退商品库存；订单/资格状态 CAS 与台账幂等键保证只释放一次。

### 1. 行为规则

| 场景 | 订单 | 资格 | 台账（`QUAL:<id>:RELEASE`） | 库存去向 | Redis 投影 |
|---|---|---|---|---|---|
| 活动进行中，消费者重试耗尽（系统失败） | 无订单（事务已回滚） | 插入 FAILED(2) `SYSTEM_BUSY` | `RELEASE_POOL`，product_delta=0、carve_delta=0 | 回活动池 1 件；`products.stock`/`carve_stock` 不变 | afterCommit 调 `seckill_release_pool.lua` +1 池库存并清槽位/inflight |
| 活动已结束，消费者重试耗尽 / 在途资格处理时发现已结束 | 无订单 | 插入 FAILED(2) `SYSTEM_BUSY` 或 `ACTIVITY_ENDED` | `RELEASE_PRODUCT`，+1 / -1 | `products.stock`+1、`carve_stock`-1 | afterCommit 清槽位/inflight |
| 15 分钟支付超时（`pay_expire_at <= NOW()`） | `待支付`→`已取消` | 1→3 RELEASED `PAY_TIMEOUT` | 进行中 `RELEASE_POOL`；已结束 `RELEASE_PRODUCT` | 进行中回池；已结束退商品库存 | 回池：Lua +1 且清 `S|orderNo`/inflight；退商品：清槽位/inflight |
| 用户取消待支付订单 | `待支付`→`已取消` | 1→3 RELEASED `USER_CANCEL` | 同上 | 同上（按取消时活动状态决定） | 同上 |
| 活动结束任务 | 所有该活动 `待支付`→`已取消` | 1→3 RELEASED `ACTIVITY_END` | 每单 `RELEASE_PRODUCT`；活动池剩余另记 `ACT:<activityId>:PROD:<pid>:END_RETURN`（`ACTIVITY_END_RETURN`，delta=回收数量） | 活动池剩余 + 待支付订单全部退回商品库存；`carve_stock` 同步减少 | 先 `seckill_end_drain.lua` 清零活动池并设 state.status=2；afterCommit 清单个订单槽位 |

活动结束与进行中释放的判定：`seckill_activity.status=2` 或当前时间已到 `end_at`（`!now.isBefore(endAt)`）。`frozen` 不影响在途/已落单订单的释放方向。

### 2. 新增/修改文件

| 文件 | 作用 / 与旧代码关联 |
|---|---|
| `Repository/SeckillReleaseRepository.java` | 释放路径专用数据访问：扫描到期订单/到期活动、锁定活动/订单/资格、写失败/已释放资格、写台账、更新 `products.stock` 与 `carve_stock`、活动结束回收/纠正台账 |
| `Repository/SeckillRedisRepository.java` | 新增 `clearSlot`（兼容 P|/S|）、`returnToPool`（`seckill_release_pool.lua`）、`drainActivityPool`（`seckill_end_drain.lua`）；原有 `clearProcessingSlot` 委托 `clearSlot` |
| `src/main/resources/redis/seckill_release_pool.lua` | 进行中回池幂等脚本：检查 state/stock、到达结束时间/status=2 时返回 ENDED 不 +1；`rel:<qualId>` marker 防重复 +1；清 `P|`/`S|` 槽位与 inflight |
| `src/main/resources/redis/seckill_end_drain.lua` | 活动结束回收脚本：`end-return` marker 存在时返回已记录数量；否则读活动池清零、持久记录数量、把 state.status 置 2 |
| `src/main/resources/redis/seckill_slot_clear.lua` | 扩展 ARGV[2]=orderNo，支持清理 `S|orderNo` 成功槽位（超时/取消/活动结束必须清掉成功槽位用户才能重新抢） |
| `Service/SeckillReleaseService.java` + `Impl/SeckillReleaseServiceImpl.java` | 统一释放编排：先锁活动行，再锁订单/资格；活动结束/超时/取消/系统失败共用一个释放实现；afterCommit 更新 Redis 投影；竞争时纠正到商品库存 |
| `Scheduler/SeckillReleaseScheduler.java` | 定时扫描：到期未支付秒杀单（默认 10s）与到期活动（默认 1s）；单订单/单活动独立事务，失败下一轮重试 |
| `Service/Impl/SeckillOrderServiceImpl.java` | 消费者发现活动结束的在途失败改为调用 `SeckillReleaseService.releaseQualifiedWithoutOrder(event, "ACTIVITY_ENDED")`，不再自己写失败资格/退商品库存，避免两套释放逻辑 |
| `Mq/SeckillSystemFailureHandler.java` + `Config/SeckillKafkaConfig.java` | Kafka 监听器重试耗尽后，自定义 recoverer 先调统一释放（SYSTEM_BUSY）再投 DLT；释放失败只记日志仍投 DLT，库存留给后续卡住清扫/对账 |
| `Service/Impl/OrdersServiceImpl.java` | 复用现有取消入口：订单是秒杀单（`order_type=1`）时转调 `SeckillReleaseService.cancelPendingOrder`，普通订单取消逻辑不变 |
| `Repository/OrdersRepository.java`（原有逻辑） | 仍保留 `cancelOrders` 的秒杀保护；待支付秒杀单在 Service 层被引导到统一释放；支付回调 `confirmSeckillPayment` 与关单共用订单行锁，先提交者生效 |
| `application.yaml` | 新增 `app.seckill.release-batch-size`、`timeout-scan-ms`、`activity-end-scan-ms`、`release-initial-delay-ms` |
| `Repository/SeckillOrderRepository.java` | 移除已迁移到 `SeckillReleaseService` 的失败资格/商品库存释放方法，避免重复实现 |

### 3. 并发与幂等设计

1. **锁顺序统一**：所有会决定库存去向的路径都先 `SELECT ... FROM seckill_activity WHERE id=? FOR UPDATE` 锁活动行，再锁订单行和资格行。活动结束任务、超时/取消/系统失败释放因此对同一活动串行；支付回调只锁订单行且不反向请求活动锁，不会与释放形成环形等待。
2. **状态 CAS**：关单 `UPDATE orders ... WHERE id=? AND status='待支付'` 必须恰好 1 行；资格状态 `UPDATE seckill_qualification ... WHERE qualification_id=? AND status=1` 同样；任何并发支付先提交时，释放方重锁订单后会看到 `待发货` 并跳过，支付回调遇到已取消订单走 `LATE_PAYMENT_REFUND`。
3. **台账唯一键**：每个资格的所有释放动作共用一个 `idem_key = QUAL:<qualId>:RELEASE`，`RELEASE_POOL` 与 `RELEASE_PRODUCT` 互斥，重复任务/重复回调不会二次释放。
4. **Redis 投影幂等**：`rel:<qualId>` marker（7 天）防止 afterCommit 重复 +1；活动结束 marker `end-return` 持久保存已回收数量，DB 事务失败后下一轮拿到同一金额重放，不会二次加回商品库存。
5. **活动结束竞争处理**：若“回活动池”的 DB 事务提交后、afterCommit 执行前活动已结束，`seckill_release_pool.lua` 读到 state.status=2 或已到结束时间，返回 ENDED 且不 +1；Java 侧在 afterCommit 里用 `REQUIRES_NEW` 写一条 `QUAL:<qualId>:RELEASE_PRODUCT_CORRECTION` 台账并退商品库存，使库存最终落到正确位置。
6. **活动结束任务的幂等重试**：先对每个活动商品调 `seckill_end_drain.lua`（返回池库存清零金额，marker 持久），再在同一个 DB 事务内写 `ACT:...:END_RETURN` 台账、加商品库存、减 carve，再关待支付单、最后把活动 status 置 2；DB 回滚时 Redis marker 仍在，下一轮返回同一金额，不会重复回收。
7. **Redis 投影失败策略**：与 Step 2a 一致，DB 是权威；afterCommit 的 pool 返回/槽位清理失败只告警不回滚 DB，后续由卡住清扫/对账/解冻（尚未实现）修复。活动结束回收 `drainActivityPool` 在事务内执行，Redis 异常会抛出并使 DB 回滚、任务重试；若 Redis 状态/库存键缺失，返回 SYSTEM_BUSY 同样回滚等待人工/对账处理。

### 4. Kafka 消费者失败接入

`SeckillKafkaConfig` 的 `DeadLetterPublishingRecoverer` 外包一层自定义 `ConsumerRecordRecoverer`：

```text
listener 异常 → DefaultErrorHandler 指数退避重试 3 次（1s/2s/4s）
  → 仍失败：SeckillSystemFailureHandler 解析原消息并 releaseQualifiedWithoutOrder(event, "SYSTEM_BUSY")
  → 无论释放是否成功，继续投递 seckill.qualified.dlq.v1
```

- 释放成功：活动进行中资格 FAILED SYSTEM_BUSY + `RELEASE_POOL` + Redis 回池；活动已结束则 `RELEASE_PRODUCT` + 商品库存，随后消息进 DLT 供排障/重放。
- 释放失败（如 DB 不可用）只记录日志，消息仍进 DLT，避免死循环；该资格/库存等待后续卡住清扫与对账处理。
- 原消息解析失败（非 JSON/空消息）无法定位资格，直接进 DLT，不释放库存。

### 5. 验证结果（本地 MySQL + fake Redis）

> 真实 Redis 6379 与 Kafka broker 仍未启动，无法验证 Lua 脚本的真实执行与 Kafka recoverer 的运行时行为；本轮用 Spring 上下文 + MySQL + 覆写 `SeckillRedisRepository` 返回值的 fake bean 验证 DB 编排与 afterCommit 回调。

- 全量源码 `javac --release 21 -parameters` exit 0。
- 临时 Spring 上下文 harness（非 Web、in-process、禁用定时任务）7 项检查全部通过：
  1. 进行中系统失败 → 资格 FAILED SYSTEM_BUSY、`RELEASE_POOL`(0/0)、调用 Redis 回池、`products.stock`/`carve_stock` 不变；
  2. 已结束系统失败 → `RELEASE_PRODUCT`(+1/-1)、商品库存 +1、carve -1；
  3. 进行中 15 分钟超时 → 订单已取消、资格 RELEASED PAY_TIMEOUT、`RELEASE_POOL`；
  4. 用户取消经 `OrdersService.cancelOrders` 正确路由 → 订单已取消、资格 RELEASED USER_CANCEL、`RELEASE_POOL`；
  5. 已结束时超时 → `RELEASE_PRODUCT`(+1/-1)；
  6. 回池投影返回 ENDED（模拟活动结束竞争）→ 新增纠正台账 `QUAL:<id>:RELEASE_PRODUCT_CORRECTION`、商品库存 +1/carve -1；
  7. 活动结束任务（fake `drainActivityPool=3` + 1 个待支付单）→ 活动 status=2、待支付单关闭、`ACTIVITY_END_RETURN`(3/-3)、订单释放 `RELEASE_PRODUCT`(+1/-1)、商品库存 +4、carve 7→3、重复调用幂等。
- harness 结束后已清理测试活动/订单/资格/台账并恢复 product 1/2/3 的 stock/sales（恢复值：1:379/8939、2:688/25776、3:151/22066）。
- **未验证**：真实 Redis 上 3 个新增/修改 Lua 脚本、afterCommit 真实槽位清理、`SeckillReleaseScheduler` 的自动触发（本轮手动调用服务，任务初始延迟调大）、Kafka 监听器 recoverer（in-process 模式未加载 `SeckillKafkaConfig`）、多实例并发与真实支付回调竞争场景。

### 6. 本轮未做 / 下一步

1. 真实 Redis + Kafka 环境联调：验证脚本、事件重投、DLT 后资格失败释放、活动结束自动扫描。
2. ~~卡住清扫（60s 未落单/释放）与对账、冻结/解冻、管理接口（原设计第 4 步）；当前 afterCommit Redis 失败或系统失败释放也失败时，需要靠这些任务兜底。~~ 已完成，见第十四节（真实 Redis/Kafka 运行时联调仍需环境）。
3. 结果查询 API 与前端轮询（用户查询“资格已恢复可重新抢”等文案）仍待做；活动创建/预热、Redis state/stock 初始化、冻结同步已完成（第十四节）。
4. `RESERVE` 台账、秒杀通知/搜索 Outbox 事件、指标告警面板仍待做。

---

## 十三、Python 客服内部接口 P0/P1（2026-12-20）

> 目标：为 Python 客服模型补齐「我的订单 / 订单详情 / 我的优惠券 / 可领券 / 订单试算 / 商品评价列表 / 购物车 / 收藏 / 收货地址」查询工具所需的 `/internal/**` 接口。全部沿用 `PythonAgentInterceptor`（`X-User-Id` + `X-Internal-Token`）鉴权与 `Result{code,message,data}` 响应包装；语义均为只读（试算不落库、不核销）。Python 侧工具调用代码本轮未改。

### 1. 接口清单

| # | 方法与路径 | 返回 data | 复用 / 说明 |
|---|---|---|---|
| 1 | `GET /internal/orders?status=&page=&size=` | `PageResult<OrderListItemVO>`：`total/page/size/hasMore/items`，每项含 `orderNo/status/orderType/createdAt/paidAt/payExpireAt/shipTime/receiveTime/itemAmount/shipFee/discount/payAmount/items[{productId,productName,spec,quantity,price,reviewed}]` | 复用 `OrdersService.getOrders(userId, status)`；`status` 默认 `all`；`page` 默认 1；`size` 默认 5、**超过 20 按 20 截断**；列表不返回 `addressSnapshot`、不返回 `id/userCouponId` |
| 2 | `GET /internal/orders/{orderNo}` | `OrderDetailVO`：订单字段 + `items` + 脱敏 `addressSnapshot{name,phoneMasked,region,detail}` + `userCouponId` + `orderType` | 复用 `OrdersService.getOrderDetail(orderNo, userId)`，归属校验沿用；订单不存在/不属于当前用户由 `BizException(ORDER_NOT_FOUND)` 返回 **40006**（HTTP 400，见 `GlobalExceptionHandler`） |
| 3 | `GET /internal/coupons/mine?status=ok\|dead\|all` | `List<UserCouponsVO>`（`id` 即 `user_coupons.id`，也就是试算/下单的 `couponId`） | 复用 `CouponsService.mineCoupons(userId, status)`；`status` 默认 `all`，入参归一为小写；ok/dead 过滤规则仍只在 `CouponsRepository` SQL 中 |
| 4 | `GET /internal/coupons/available` | `List<CouponsTemplateVO>` | 复用 `CouponsService.listCoupons()`；**本轮扩展 VO 新增 `validDays/totalStock/claimedCount/remainingStock`**，可回答“能领多少天/还剩多少张”；对原 `/api/coupons/available` 为加法变更，前端 `mapTemplate` 忽略新字段 |
| 5 | `POST /internal/orders/preview` | `OrderPreviewVO`：`itemAmount/shipFee/discount/payAmount/userCouponId/couponMessage` | 请求体复用 `OrdersDTO`（`items[{productId,spec,quantity}]` + `couponId`，可不传 `addressId`）；复用 `OrdersService.previewOrders`，`@Transactional(readOnly = true)`，不扣库存、不核销券；未达门槛由 Java 返回 `couponMessage`（如「满200元可用」） |
| 6 | `GET /internal/products/{id}/reviews?page=&size=&rating=` | `PageResult<ReviewItemVO>`：`total/page/size/hasMore/items[{id,productId,rating,content,spec,usefulCount,updateTime,images}]` | 复用 `ReviewsService.getProductReviews(productId, ReviewQueryDTO)`；`page` 默认 1、`size` 默认 5、**超过 10 按 10 截断**；`rating` 可选；去掉 `userName/avatar/useful`，返回前映射为裁剪 VO |
| 7 | `GET /internal/cart` | `CartVO`（`items[{id,productId,name,spec,price,quantity,selected,subtotal}]`、`totalQuantity`、`selectedAmount`） | 复用 `CartService.buildCart(userId)`，字段原样返回 |
| 8 | `GET /internal/favorites` | `List<FavoriteProductVO>`：`{id,name,category,price,originalPrice,stock,sales}` | 复用 `FavoriteService.getFavoriteProducts(userId)` 后裁剪 |
| 9 | `GET /internal/addresses` | `List<AddressListItemVO>`：`{id,name,phoneMasked,region,detail,isDefault}` | 复用 `AddressService.getAddress(userId)`；**不返回明文 phone**，统一经 `PhoneMaskUtil.mask` 脱敏为 `138****5678` |

### 2. Java 改动与旧代码关联

| 文件 | 改动 / 关联 |
|---|---|
| `VO/OrderItemsVO.java` | 增加 `productName`（加法字段，原前端不受影响） |
| `VO/OrdersVO.java` | 增加 `shipTime`、`receiveTime`（加法字段，原前端不受影响） |
| `Repository/OrdersRepository.java` | 修复 `getOrdersItems`：SQL 早已 SELECT `oi.product_name`，但行映射漏了 `item.setProductName(...)`，导致 `OrderItemsVO.productName` 永远为 null；补上后列表/详情/原 `/api/orders` 都会带出商品名 |
| `VO/CouponsTemplateVO.java` | 增加 `validDays/totalStock/claimedCount/remainingStock` |
| `Service/Impl/CouponsServiceImpl.java` | `listCoupons()` 在原有 `BeanUtils.copyProperties` 后计算 `remainingStock = max(0, totalStock - claimedCount)` |
| `Utils/PhoneMaskUtil.java`（新增） | 手机号脱敏工具：11 位输出 `138****5678`，其它长度保留首尾中间打码；订单详情地址快照与地址列表共用 |
| `VO/OrderListItemVO.java`、`VO/OrderDetailVO.java`、`VO/MaskedAddressVO.java`、`VO/AddressListItemVO.java`、`VO/FavoriteProductVO.java`、`VO/ReviewItemVO.java`（新增） | 内部接口专用返回模型：裁剪字段、隔离 `addressSnapshot`/`userId` 等敏感或无关数据 |
| `Agent/AgentService/InternalQueryService.java`（新增） | 内部查询编排层：调用现有 `OrdersService/CouponsService/CartService/FavoriteService/AddressService/ReviewsService`，负责分页兜底（订单 size≤20、评价 size≤10）、字段裁剪、地址脱敏、评价 VO 映射；不复制计价/优惠券/归属校验规则 |
| `Agent/AgentController/InternalController.java` | 在原有商品搜索/回表/评价汇总/上下文接口旁新增上述 9 个 `@GetMapping/@PostMapping` 方法，全部通过 `UserContext.requireUserId()` 取当前内部用户 |
| `Interceptor/PythonAgentInterceptor.java` | 鉴权通过后再写入 `UserContext.setUserId(userId)`，避免 token 校验失败直接 return false 时 ThreadLocal 残留、线程复用串到下一个请求（新接口依赖 UserContext 读取本人数据，因此一并修正） |

### 3. 验证结果（本地 MySQL 临时库 + 实际启动应用）

- Maven wrapper 仍受本机 `.m2` 锁与 `target/classes` 写权限限制，无法直接 `mvnw compile`；改用离线 `dependency:build-classpath` 生成依赖清单 + `javac --release 21 -parameters` 全量编译 **168 个 Java 源码 exit 0**。
- 通过 `mysqldump --no-data` 克隆 `saleswithagent` 表结构到临时库 `saleswithagent_verify`，写入测试用户/商品/地址/7 笔用户 1 订单（含普通单、秒杀单、待支付/待发货/待收货/已完成/已取消）/订单项/优惠券/购物车/收藏/评价，启动应用在 `18080` 端口，仅用 `X-User-Id: 1` + 内部 token 调用新接口；验证结束后已停止应用、删除临时库与临时文件。
- 实测结果：
  - 订单列表默认：`total=7, page=1, size=5, hasMore=true`，items 按 `created_at DESC`；`status=待发货` → `total=3`；`page=2&size=5` → 2 条且 `hasMore=false`；`size=50` → 返回 `size=20`；`page=0&size=0` 回落到默认 1/5；响应中无 `addressSnapshot`、商品 `productName` 正常返回。
  - 订单详情：`addressSnapshot` 仅 `name/phoneMasked/region/detail`（`138****5678`），无明文手机号；`orderType`、`shipTime`、`receiveTime`、`userCouponId`、`reviewed`、秒杀单 `payExpireAt` 均正确；查询他人订单与不存在订单均返回 `code=40006`（HTTP 400）。
  - 优惠券：`mine?status=ok` 返回 2 张未使用未过期；`dead` 返回 2 张（已使用 + 已过期）；`all` 返回 4 张；`available` 返回 `validDays/totalStock/claimedCount/remainingStock`（如模板 3 `remainingStock=60`）。
  - 试算：199 元用满 200 减 20 券 → `discount=0, payAmount=199, userCouponId=null, couponMessage=满200元可用`；同商品 qty=2 → `itemAmount=398, discount=20, payAmount=378, userCouponId=88`；50 元数码商品用满 50 减 5 券 → `payAmount=45`。
  - 评价列表：商品 101 `total=4`，按 `updated_at DESC`；`rating=1` → `total=1`；`size=50` → `size=10`；空 `rating=` 正常按不筛选处理；每项仅 `id/productId/rating/content/spec/usefulCount/updateTime/images`，无 `userName/avatar/useful`；`images` 目前为空数组（`reviews` 表无图片列，查询也未读取）。
  - 购物车：2 行、`totalQuantity=5`、`selectedAmount=398.00`；收藏：按收藏倒序裁剪为 7 个字段；地址：仅 `phoneMasked=138****5678`；错误 token 返回 HTTP 401 `{code:401,message:"请求头错误"}`；全部 27 个响应文件检索无明文手机号。
- 未验证：Python 工具侧实际调用与端到端会话（本仓库 `agent-service` 目录为空，Python 接入不在本轮改动范围）；真实生产数据上的权限越权组合（仅覆盖他人订单/本人地址）。

### 4. 本轮未做 / 下一步

1. Python `@tool` 侧对接这 9 个接口（订单列表/详情、优惠券、试算、评价、购物车、收藏、地址），并保持「能取消」判断使用详情里的 `status=待发货 && orderType=0`。
2. 评价图片：若需要 `images` 返回真实内容，需要给 `reviews` 增加图片存储/查询链路；当前统一返回 `[]`。
3. 订单列表当前在 `getOrders` 全量结果上内存切片（为复用现有方法签名、不改 `OrdersRepository.getOrders`）；订单量增长后可下沉为 SQL `LIMIT/OFFSET` 或游标分页。
4. 地址/订单快照的脱敏目前仅覆盖内部接口返回；`OrdersServiceImpl.getOrders` 原有日志会打印完整订单对象（含地址快照），后续可收敛日志中的 PII。
5. Maven wrapper 编译阻塞仍在：需修复本机 `C:\Users\aswe\.m2` 与 `target` 的 ACL/锁权限后，再以 `mvnw test` 补充自动化测试。

---

## 十四、秒杀 Step 4：卡住清扫 / 对账隔离 / 冻结解冻 / 管理接口（2026-12-20）

> 补齐第十二节遗留的第 4 步。核心原则：管理操作全部带 `requestId` 审计幂等；Redis 状态/库存操作都有失败关闭或方向安全的同步顺序；对账只发现差异、落证据并冻结活动，不自动修改库存；卡住清扫只有在确认不在 relay pending 且 Kafka 消费组无 lag 后才释放。

### 1. 管理接口

鉴权：`/api/admin/seckill/**` 先由现有 `JwtAuthenticationInterceptor` 解析 JWT 得到操作人 `UserContext`，再由新增 `SeckillAdminInterceptor` 校验 `X-Admin-Token`（配置 `app.seckill.admin-token`，默认 `dev-seckill-admin-token`，正式环境必须通过 `SECKILL_ADMIN_TOKEN` 覆盖）。当前项目没有用户角色表，这是最小权限方案；正式环境应替换为角色/网关鉴权。

| 方法与路径 | 行为 |
|---|---|
| `POST /api/admin/seckill/activities` | 创建活动：校验时间窗/商品/库存；按商品 id 排序锁 `products` 行，从 `products.stock` 划出库存并写 `CARVE_IN` 台账；写 `CREATE` 审计；在事务内调用 `seckill_init_activity.lua` 原子初始化 Redis `state` 与所有活动商品 `stock` |
| `GET /api/admin/seckill/activities/{activityId}` | 查询活动 DB 字段、`carve_stock` 与 Redis 实时活动池库存（Redis 不可用时仅 pool 显示 null，不失败） |
| `POST /api/admin/seckill/activities/{activityId}/freeze` | 冻结：Lock 活动行 → DB `frozen=1` → Redis `state.frozen=1` → `FREEZE` 审计。冻结失败时 DB 撤销，方向安全（不会出现 DB 未冻结/Redis 已冻结放行） |
| `POST /api/admin/seckill/activities/{activityId}/unfreeze` | 解冻：Lock 活动行 → DB `frozen=0` → `UNFREEZE` 审计 → 提交后 afterCommit 写 Redis `state.frozen=0`；Redis 失败只保持冻结（方向安全），相同 requestId 重放会再同步 Redis |
| `POST /api/admin/seckill/activities/{activityId}/products/{productId}/stock/adjust` | 调整库存：`delta>0` 从 `products.stock` 划入活动池（受商品库存限制，`CARVE_IN`，台账 -q/+q）；`delta<0` 只能从活动池可抢库存退回商品库存（`seckill_adjust_stock.lua` 校验可用池，`CARVE_OUT`，台账 +q/-q）；同时更新 `products.stock`、`carve_stock`、Redis 库存和 `ADJUST_IN/ADJUST_OUT` 审计 |
| `POST /api/admin/seckill/reconcile/activities/{activityId}` | 手动触发单活动对账，返回本次 `newDiffCount/openDiffCount/frozen` |
| `GET /api/admin/seckill/reconcile/diffs?status=OPEN&limit=100` | 查询对账差异证据 |
| `POST /api/admin/seckill/reconcile/diffs/{diffId}/resolve` | 人工标记差异 `FIXED`（写 `resolved_by/resolved_at` + `RESOLVE_DIFF` 审计）；**不自动解冻**，需要再显式调用 unfreeze |

补充生命周期：新增 `SeckillMaintenanceScheduler.activateDueActivities`，每秒扫 `status=0 AND start_at<=NOW() AND end_at>NOW()`，通过 `SeckillAdminService.activateDueActivity` 把 DB 状态 `0→1` 并同步 Redis `state.status=1`（`seckill_set_status.lua`）。结束仍由第十二节 `endActivity` 处理。

管理操作幂等：
- 每个写请求必须带 `requestId`（≤64）；`seckill_admin_audit.uk_seckill_admin_request` 唯一；
- 相同 requestId + 相同 action/activity 重放直接返回当前活动视图，不重复扣库存/写台账/写审计；不同 action 或 activity 复用 requestId 返回业务错误；
- 库存调整的 Redis 投影用 `sk:{a<id>}:p:<pid>:adj:<requestId>` 存带符号 delta：同 requestId 同 delta 返回 `ALREADY`，不同 delta 返回 `CONFLICT`；DB 事务失败后重试可凭该 marker 幂等完成 DB 侧落账。

### 2. 对账

`SeckillReconcileServiceImpl.reconcileActivity`（`@Transactional(isolation=READ_COMMITTED)`，先锁活动行）：

1. `state` 一致性：Redis state 的 `status/frozen/startAtMs/endAtMs` 与 DB 活动一致，缺失或不一致 → `STATE_MISMATCH`（product_id=0）；
2. `carve_stock` 与台账一致：`carve_stock == SUM(seckill_stock_ledger.carve_delta)` → 否则 `CARVE_LEDGER_MISMATCH`；
3. 活动池公式：`期望 Redis pool = carve_stock - 待支付秒杀单数 - 已支付秒杀单数(paid_at 非空) - Redis inflight 数量`，与 Redis stock 不一致或 stock 缺失/非数字 → `POOL_MISMATCH`；
4. `carve_stock<0` 或 Redis pool<0 → `NEGATIVE_STOCK`。

发现差异后：在活动行锁内延迟 `reconcile-recheck-delay-ms`（默认 200ms）再算一次，降低与 afterCommit 投影的短窗口误报；仍不一致则按 `(activity_id, product_id, diff_type)` 写一条 OPEN 差异（已有 OPEN 不重复写），并将 DB `frozen=1`、写 `RECONCILE_FREEZE` 审计（operator_id=0，requestId `RECONCILE:<activityId>:<anchorDiffId>`）。随后尝试同步 Redis `state.frozen=1`；同步失败不回滚 DB 差异/冻结证据，只记错误并在下一轮对账（仍存在 OPEN 差异且活动未结束）继续重试，避免 Redis 异常时丢失差异证据。**不自动改库存/订单/资格**。Redis 故障期间受理 Lua 本身也是失败关闭，但若 Redis 恢复且下一轮对账尚未执行，存在短暂冻结标志未同步的窗口，真实环境应配合监控缩短该窗口。

自动对账范围：`status<>2 AND end_at>NOW()` 的活动（含被冻结的活动）；每轮活动数由 `reconcile-batch-size` 限制。已结束活动可通过管理接口手动对账。

### 3. 卡住资格清扫

Redis 契约新增：

```text
sk:{a<id>}:p:<pid>:inflight-data   HASH   qualificationId -> userId（受理 Lua 与 inflight 同脚本写入；终态脚本 HDEL）
sk:{a<id>}:p:<pid>:adj:<requestId> STRING 管理库存调整幂等 delta
```

`SeckillStuckCleanupServiceImpl`（由 `SeckillMaintenanceScheduler` 默认每 30s 调用，阈值默认 60s，`stuckAfterMs`/batch 可配）：

- 候选：`ZRANGEBYSCORE inflight -inf (now-threshold)` 取资格 id，通过 `inflight-data` 取 userId；
- **DB 已有资格**：已成单 → `markOrdered` 修复槽位投影；失败/已释放 → `clearSlot` 清理槽位与 inflight；已退款 → 只清处理中/inflight，保留成功槽位；均不调用释放服务，避免二次释放；
- **DB 无资格但订单已存在** → `markOrdered` 修复投影；
- **DB 无订单无资格**：kafka 模式下要求
  1. `app.outbox.mode=kafka` 且 `SeckillKafkaLagInspector.consumerLag()` 成功返回 0（消费组不存在/分区无已提交位点/broker 不可达都视为无法确认，跳过整轮）；
  2. `seckill.qualified.v1` 的 Kafka 消费组所有分区 `latest offset - committed offset` 总和为 0；
  3. Redis Stream relay 的 pending 列表中没有该 qualificationId（`XPENDING + XRANGE`，待确认数量达到 `stuck-pending-scan-limit` 视为不完整，跳过该活动商品）；
  确认后才调用 `SeckillReleaseService.releaseQualifiedWithoutOrder(event, "SYSTEM_BUSY")`（活动进行中回池/已结束退商品库存 + 写台账 + 清槽位）；
- in-process 模式（无 Kafka 中继/消费者）：不进行 Kafka 确认，超过阈值直接按系统失败释放（避免本地模式永久卡死）；生产必须使用 `app.outbox.mode=kafka`；
- 指标：`seckill.stuck.cleaned`、`seckill.stuck.projection_fixed`、`seckill.stuck.skipped`、`seckill.stuck.failed`。

清扫的边界：只扫 Redis inflight 中的资格；inflight 缺失但槽位/DB 不一致的情况由对账 `POOL_MISMATCH` 发现并冻结。当前清扫基于应用时钟计算阈值（与 Lua 的 Redis TIME 有微小漂移容忍）。

### 4. 新增/修改文件

| 文件 | 作用 / 与旧代码关联 |
|---|---|
| `Repository/SeckillAdminRepository.java` | 管理员审计查询/写入、活动创建（生成主键）、活动/活动商品/商品行锁、冻结/状态更新、商品库存划出/退回、活动开始扫描 |
| `Repository/SeckillReconcileRepository.java` | 对账扫描活动、待支付/已支付单数、台账 carve 汇总、差异插入/查询/解决 |
| `Service/SeckillAdminService.java` + `Impl/SeckillAdminServiceImpl.java` | 管理操作编排、requestId 幂等、事务、Redis 同步顺序、活动开始 0→1 |
| `Service/SeckillReconcileService.java` + `Impl/SeckillReconcileServiceImpl.java` | 对账计算、差异落库、自动冻结、差异解决 |
| `Service/SeckillStuckCleanupService.java` + `Impl/SeckillStuckCleanupServiceImpl.java` | 卡住资格投影修复 / 确认后释放 |
| `Scheduler/SeckillMaintenanceScheduler.java` | 活动开始同步、卡住清扫、对账三个定时任务 |
| `Mq/SeckillKafkaLagInspector.java` | kafka 模式下的 AdminClient 消费组 lag 检查（懒创建、3s/5s 超时） |
| `Controller/SeckillAdminController.java`、`Interceptor/SeckillAdminInterceptor.java`、`Config/WebMvcConfig.java` | 管理接口路由、JWT 之上叠加 X-Admin-Token 第二因子 |
| `DTO/SeckillActivityCreateDTO.java`、`SeckillActivityProductCreateDTO.java`、`SeckillAdminActionDTO.java`、`SeckillStockAdjustDTO.java`、`SeckillResolveDiffDTO.java` | 管理请求模型 |
| `VO/SeckillActivityAdminVO.java`、`SeckillActivityProductAdminVO.java`、`SeckillReconcileDiffVO.java`、`SeckillReconcileResultVO.java` | 管理返回模型 |
| `Common/SeckillRedisKeys.java`、`Repository/SeckillRedisRepository.java` | 新增 inflight-data、adj marker 与初始化/冻结/状态/调整/对账/清扫查询方法 |
| `src/main/resources/redis/seckill_accept.lua` | KEYS[6] inflight-data 写入/PEXPIREAT，供清扫定位用户 |
| `src/main/resources/redis/seckill_slot_ordered.lua`、`seckill_slot_clear.lua`、`seckill_release_pool.lua` | 增加 HDEL inflight-data，保持终态清理一致 |
| `src/main/resources/redis/seckill_init_activity.lua`、`seckill_set_frozen.lua`、`seckill_set_status.lua`、`seckill_adjust_stock.lua` | 新增管理/生命周期原子脚本 |
| `application.yaml` | 新增 `admin-token`、卡住清扫、对账、活动开始扫描、维护初始延迟配置 |

### 5. 验证结果（本地 MySQL + fake Redis）

- 全量源码 `javac --release 21 -parameters` exit 0；9 个 Lua 资源被 `SeckillRedisRepository` 构造函数成功加载（fake 子类继承构造）。
- 临时 Spring 上下文 harness（非 Web、in-process、任务初始延迟调大、fake Redis 覆盖 12 个 Redis 方法）8 项检查全部通过：
  1. 创建活动：商品 1/2 库存从 products 划出（-5/-3），`carve_stock=5/3`，`CARVE_IN` 台账 -5/+5、-3/+3，审计 CREATE，Redis state/stock 初始化；同 requestId 重放返回同 activityId 且无额外扣减/审计；
  2. 商品库存不足创建被拒绝，无审计、无库存变化；
  3. 冻结 DB/Redis 均置 1、重复 requestId 审计幂等；解冻 DB 0、afterCommit 后 Redis frozen=0；重放幂等；
  4. 库存调整 +4：products -4、carve 5→9、Redis pool 5→9、`ADJUST:...:IN` 台账；-2：products +2、carve 9→7、Redis pool 7、`CARVE_OUT` 台账；-100 因活动池可抢不足被拒且无审计；+4 重放幂等；
  5. 干净活动对账 `newDiff=0/openDiff=0/frozen=false`；
  6. 人为把 Redis pool 改成 6 后对账 → 生成 1 条 `POOL_MISMATCH`、DB/Redis 均冻结、`RECONCILE_FREEZE` 审计 1 条；再次对账不重复生成差异/审计；
  7. 差异 resolve 为 FIXED、写 `resolved_by` 与 `RESOLVE_DIFF` 审计；重新 unfreeze 后 Redis frozen=0；
  8. 卡住清扫：已成单资格修复投影、失败资格清槽位、无 DB 记录资格经 `releaseQualifiedWithoutOrder(SYSTEM_BUSY)` 写失败资格 + RELEASE_POOL；kafka 模式下 relay pending 内资格跳过、lag=0 且不在 pending 的资格释放、lag=1 整轮跳过。
- harness 结束清理测试活动/订单/资格/台账/审计/差异并恢复 product 1/2/3 stock/sales 基线（1:379/8939、2:688/25776、3:151/22066）；本地库无残留测试活动/差异/审计。
- **未验证**：真实 Redis 上全部 Lua 脚本、真实 Kafka AdminClient 的 lag 查询与 pending 确认、`SeckillMaintenanceScheduler` 的自动触发（harness 手动调用服务并调大 initialDelay）、管理接口 HTTP 路由/JWT+X-Admin-Token 拦截器（只完成编译和 Bean 装配，未用真实 HTTP 请求测试）、多实例并发清扫/对账。

### 6. 本轮未做 / 下一步

1. 真实 Redis + Kafka 环境联调管理接口、对账、卡住清扫、活动开始/结束自动任务、Kafka lag 确认，以及 Lua 脚本的原子性与重复执行。
2. 对账目前只校验 state/carve/台账/活动池公式，不校验 `products.stock` 本身绝对值（缺少期初商品库存快照）；退款（资格 4/已支付单退款回商品库存）流程尚未实现，公式未覆盖 refund。
3. 活动创建未做 Redis 初始化失败后的跨系统自动重放/对账修复（当前初始化在 DB 事务内执行，Redis 失败会回滚 DB；活动创建成功但 DB 提交失败时可能留下孤儿 Redis 键）。
4. 秒杀结果查询 API（提交结果轮询）、`RESERVE` 类台账、秒杀通知/搜索 Outbox 事件、指标告警面板仍待做；已有管理接口没有前端页面。订单列表/详情「待支付」展示与倒计时已完成，见第十五节。
5. 对账差异与运维告警目前只记日志/Micrometer 计数，没有接入外部告警渠道；管理审计 `requestId` 重放校验只校验 action/activity，不校验请求参数是否与首次完全一致。
6. 已有手工创建的历史活动没有 `CARVE_IN` 台账时，对账会报 `CARVE_LEDGER_MISMATCH`；正式数据应统一通过管理接口创建活动。

---

## 十五、前端订单列表/详情「待支付」展示与倒计时（2026-12-20）

> 本轮只改 `src/main/resources/static` 下的前端文件，未改任何 Java/Controller/Service；复用已有 `GET /api/orders`、`GET /api/orders/{orderNo}`、`POST /api/orders/{orderNo}/cancel` 与订单 VO 中已经返回的 `orderType/payExpireAt/paidAt` 字段。

### 1. 改动内容

| 文件 | 改动 / 与旧代码的关联 |
|---|---|
| `js/api.js` | `mapOrder` 增加 `ot`（orderType）、`exp`（payExpireAt 转毫秒）、`paidAt/shipT/receiveT`；新增 `API.getOrderDetail(orderNo)` 映射 `GET /api/orders/{orderNo}`；不改接口请求/鉴权边界 |
| `js/utils.js` + `js/app.js` | 新增全局 `fmtCountdown(ms)`（向上取整秒，`mm:ss` 或 `h:mm:ss`）；挂到 `app.config.globalProperties`，供订单列表/详情模板使用 |
| `js/router.js` | 支持三段的 `#/me/orders/{orderNo}`，在 `Store.route` 上增加 `orderNo`；原有 `me` 登录守卫继续生效，订单列表仍为 `#/me/orders` |
| `js/components/OrderPanel.js` | 订单列表新增「待支付」筛选；订单头显示 `待支付` 与剩余时间，最后 60 秒高亮；倒计时归零后显示「已超时，正在关闭…」，最多每 3s 拉一次订单列表、最多 8 次（等待后台 10s 超时关单任务），也提供手动刷新；待支付/待发货显示取消按钮（已支付秒杀单 `ot=1` 的待发货不显示普通取消）；新增「查看详情」入口 |
| `js/components/OrderDetail.js`（新增） | 订单详情组件：通过 `API.getOrderDetail` 拉明细；待支付展示大号倒计时/已超时状态，超时后每 2s 刷新详情、最多 8 次；支持手动刷新（`refreshing`）、取消待支付/普通待发货单、返回列表；详情刷新后同步回 `Store.orders`，避免返回列表仍显示旧状态；商品/金额/地址/下单/支付/发货/收货时间按现有订单 VO 展示 |
| `index.html` | 引入 `js/components/OrderDetail.js`（在 `OrderPanel.js` 之后、`Me.js` 之前），复用现有 Vue 全局组件注册方式 |
| `css/pages.css` | 增加 `.st-待支付`、`.pcount/.urgent`、订单详情 `.od-detail/.od-hero/.paybox/.od-section` 等样式；复用现有 `--pr/--ln/--card/--surface/--shadow-*` 变量，兼容浅色/深色主题与移动端 |

### 2. 行为细节

- 倒计时基准：`payExpireAt` 经 `toMs` 转成本地毫秒；显示 `支付剩余 mm:ss`；最后 60 秒加 `.urgent`；到期后不再显示负数，改为 `已超时，正在关闭…`。
- 超时后轮询：列表与详情都只在存在已过期且状态仍为 `待支付` 的订单时轮询，分别有 8 次上限；订单变为 `已取消` 或其他终态后自动停止。后台关单任务仍通过 `SeckillReleaseScheduler` 以 10s 间隔生效，前端不修改订单状态。
- 取消：待支付秒杀单调用原有取消接口，后端 `OrdersServiceImpl` 分流到 `SeckillReleaseService`；已支付秒杀单（`待发货` 且 `ot=1`）不再展示普通取消，避免必然失败的操作；普通订单待发货取消行为不变。
- 详情入口：列表每条订单有「查看详情」按钮，路由 `#/me/orders/<orderNo>`；详情页有返回列表链接。没有支付下单接口，本轮不伪造支付按钮或支付结果。
- 数据更新：详情页每次刷新/取消成功后合并回 `Store.orders`，返回列表时 OrderPanel 会再拉一次订单列表。

### 3. 验证结果

- 修改的 6 个 JS 文件全部通过 `node --check` 语法检查（exit 0）。
- Vue 模板按现有全局组件方式人工检查标签闭合与表达式；本机浏览器运行时/真实页面联调未执行（本轮无浏览器自动化环境），需在运行中的应用刷新页面验证倒计时、超时轮询与详情跳转。
- 未改后端接口、未改数据库；若应用当前从已编译的 `target/classes/static` 提供服务，需要重启/重新构建应用以加载新的静态资源。

### 4. 本轮未做 / 下一步

1. 秒杀提交结果查询 API 与提交页轮询（当前是订单列表/详情展示，不是抢购提交结果查询）。
2. 实际支付收银台/支付渠道接入（当前只有外部支付回调契约，前端不伪造支付成功）。
3. 页面级浏览器自动化测试与移动端真机回归；当前只完成 JS 语法检查。
4. 倒计时使用用户本机时钟，客户端时钟偏差可能导致显示与后端 `pay_expire_at` 有出入；后续可在接口返回服务端时间或用服务端状态校正。

---

## 十六、订单售后 v1：仅退款 / 退货退款 + 模拟退款 + 前端申请/进度页（2026-12-20）

### 1. 规则与范围（v1）

- 只支持**普通订单**（`order_type=0`）；秒杀订单不走普通售后（库存/释放走活动池）。
- **待发货、待收货**：无时间限制，仅支持**整单仅退款**；
- **已完成**：`receive_time + 7×24h` 内（含边界）支持仅退款与退货退款；退货退款/仅退款按订单行可部分数量，累计申请数量不超过购买数量扣除未关闭/已完成售后数量；
- 其他状态、超出时间窗、类型×状态不匹配、规则未命中：统一 `AFTER_SALE_NOT_ALLOWED(40012)`，message = 「不好意思，不允许退货」；
- 申请金额由服务端按订单快照计算（待发货/待收货整单用 `pay_amount` 按行分摊；已完成按行金额扣减优惠分摊后按申请数量计算），不信任前端金额；
- 用户自述事实 `selfReportedFacts`（如 `itemOpened/qualityIssue/description`）只存 JSON 快照（未核验），不覆盖状态/时间等系统事实；
- 真实退款为**模拟**：审核通过（仅退款）或管理员确认收到退货（退货退款）时直接置 `COMPLETED` 并记录 `refund_amount/refunded_at`，不接支付渠道。

### 2. 数据模型

新增幂等建表脚本 `docs/sql/after_sale.sql`（已在本机 MySQL 执行通过，自检 `AFTER_SALE_SCHEMA_OK`）：

- `after_sale_tickets`：主单（`ticket_no` 唯一、`(user_id, idempotency_key)` 唯一、`self_reported_facts JSON`、金额/规则版本/回寄物流/审核备注/各时间点）；
- `after_sale_items`：订单行快照（`order_item_id/product_id/product_name/spec/price/quantity/refund_amount`）；
- `after_sale_logs`：每次状态流转审计（action/from/to/operator_type/operator_id/remark/trace_id）。

### 3. 接口与鉴权

- 用户端 `/api/aftersales`（JWT）：
  - `POST /api/aftersales`（Header `Idempotency-Key` 必填）；
  - `GET /api/aftersales?status=&orderNo=&page=&size=`；`GET /api/aftersales/{ticketNo}`；
  - `POST /api/aftersales/{ticketNo}/cancel`；`POST /api/aftersales/{ticketNo}/return-shipment`。
- 管理端 `/api/admin/aftersales`：`GET` 列表/详情、`POST /{ticketNo}/approve`、`/reject`、`/confirm-return`。
  - **鉴权沿用现有 `/api/admin/**` 双因子**：JWT（`JwtAuthenticationInterceptor` 识别操作人）+ `X-Admin-Token`（`SeckillAdminInterceptor` 共享密钥，`app.seckill.admin-token`，默认 `dev-seckill-admin-token`，生产用 `SECKILL_ADMIN_TOKEN` 覆盖），没有新增另一套管理员 token；操作人 id 取 `UserContext.requireUserId()`。
- Agent 只读 `/internal/aftersales`（`X-Internal-Token + X-User-Id`，`PythonAgentInterceptor`）：列表/详情，供后续 Python 回答售后进度；当前不提供 Agent 代提交接口。

状态机：

`PENDING_REVIEW` →（管理员同意，仅退款）`COMPLETED`；→（管理员同意，退货退款）`APPROVED` →（用户填回寄物流）`RETURNING` →（管理员确认收货）`COMPLETED`；
`PENDING_REVIEW` →（管理员拒绝）`REJECTED`；`PENDING_REVIEW/APPROVED` →（用户取消）`CANCELLED`。
所有迁移用带旧状态条件的 UPDATE，影响 0 行按 `AFTER_SALE_STATUS_INVALID` 处理；提交/审核对售后单或订单行 `FOR UPDATE` 锁。

### 4. 与订单域的关联/一致性

- 订单明细 VO/实体新增 `orderItemId`（`OrderItemsVO`、`OrdersItemsEntity`、`OrdersRepository.getOrdersItems` 查询 `oi.id AS order_item_id`），前端售后按订单行提交。
- 待发货/待收货仅退款审核通过：`OrdersRepository.completeUnreceivedAfterSaleRefund` 复用取消订单的领域副作用（回补库存、回退销量、退回未过期优惠券、订单置 `已取消`、发 `ORDER_CANCELED` Outbox 事件），但不走普通取消接口；
- 已完成退货退款确认收货：按售后明细回补 `products.stock`、按 `stock_deducted/sales_counted` 保护回退 `products.sales`，不退回已核销优惠券；已完成仅退款不回补库存/销量/券；履约状态 `status` 保持 `已完成`，订单摘要售后状态显示 `已退款/已退货退款`；
- 订单存在 `PENDING_REVIEW/APPROVED/RETURNING` 售后单时，`OrdersRepository.cancelOrders` / `shipOrders` / `receiveOrders` 均抛 `AFTER_SALE_IN_PROGRESS(40017)`（取消/发货/确认收货均不可与进行中售后并发）；提交售后前锁订单行，与取消订单、重复提交串行化；
- 幂等：`(user_id, idempotency_key)` 唯一；先查再锁订单后二次查，插入撞唯一键时回查返回已有单；`ticket_no` 冲突重试 3 次；
- 错误码新增 40012~40017，见 `Constant/ErrorCode`。

### 5. 前端

- 新增 `js/components/AfterSaleForm.js`：订单详情内售后申请弹窗。待发货/待收货固定整单仅退款；已完成可选仅退款/退货退款，勾选商品行与数量；选择原因、填写说明与**用户自述事实**（已拆封/质量问题/描述）；复用 `idempotencyKey()` 作为 Header，失败保留同一个键可安全重试。
- 新增 `js/components/AfterSalePanel.js`：`#/me/aftersales` 我的售后，状态筛选、取消申请、填写退货物流（公司+单号），展示自述事实/审核备注/退款金额。
- `OrderDetail.js`：显示申请售后按钮（待发货/待收货/已完成 7×24h 内，存在进行中售后或秒杀单时隐藏）、售后记录区块；存在进行中售后时禁用取消订单；申请成功后刷新详情与售后记录；订单头部显示售后状态标签（如“售后待审核/退货中/已退款/已退货退款”）。
- `OrderPanel.js`：订单列表在履约状态旁显示售后状态标签；`afterSaleActive=true` 时隐藏“取消订单”和“确认收货”按钮，避免展示必然被服务端拒绝的操作（后端同时校验 40017）。
- `index.html` 顶部增加「我的售后」入口并加载新组件；`router.js`/`Me.js` 增加 `aftersales` 标签；`api.js` 增加 `mapAfterSale` 与 `applyAfterSale/getAfterSales/getAfterSale/cancelAfterSale/submitAfterSaleReturn`，`mapOrder` 带出 `orderItemId` 及订单售后摘要字段；`pages.css` 增加售后样式（复用现有 CSS 变量）；`HelpCenter.js` 引导文案改为指向「我的-我的售后」。

### 6. 验证结果

- `mvnw.cmd -q -DskipTests compile` 通过。
- 新增 `AfterSaleServiceIntegrationTest`（`@SpringBootTest` + `@Transactional`，真实本地 MySQL、测试回滚）：13 个用例全部通过 —— 原 9 个（待发货仅退款全流程含幂等/审核/库存销量回补、重复进行中售后 40015、进行中售后时取消订单 40017、待发货退货退款/部分数量不允许、已完成退货退款全流程、已完成仅退款不动库存、超 7×24h 拒绝、167h 边界允许）+ 新增 3 个（订单售后摘要随售后流转更新：待审核/退货待寄回/退货中/已退款/已退货退款与列表同源；取消售后后摘要清空；进行中售后时发货/确认收货被 40017 拒绝）+ 新增 1 个（多次部分退货退款与累计数量：同一订单 2 件先退 1 件完成、再退 1 件完成，第三笔申请累计数量超限返回 40016，库存/销量逐笔回补）。全部 Java 测试共 22 个通过（`AfterSaleServiceIntegrationTest` 13 + 既有 `SeckillCompletionIntegrationTest` 4 + `PythonAgentStreamTest` 4 + 应用上下文 1）。
- 启动应用后验证：`/api/aftersales`、`/api/admin/aftersales` 无凭证返回 401（映射生效）；新增前端 JS 文件经应用 200 可访问；改动的 JS 文件全部 `node --check` 通过。
- 未做：真实浏览器登录态点击联调（本机 Redis 未运行，JWT 黑名单校验依赖 Redis）；真实支付渠道退款（按约定模拟）。

### 7. 新增/修改文件

- Java 新增：`Constant/AfterSaleType|AfterSaleStatus`、`Entity/AfterSaleTicket|Item|LogEntity`、`DTO/AfterSaleApply|Item|ReturnShipment|ReviewDTO`、`VO/AfterSaleTicket|ItemVO`、`Repository/AfterSaleRepository`、`Service/AfterSaleService` + `Impl/AfterSaleServiceImpl`、`Controller/AfterSaleController`、`Controller/AdminAfterSaleController`、`Agent/AgentController/InternalAfterSaleController`、`src/test/.../AfterSaleServiceIntegrationTest`。
- Java 修改：`Constant/ErrorCode`（40012~40017）、`Entity/OrdersItemsEntity`、`VO/OrderItemsVO`、`Repository/OrdersRepository`（订单行 id、公开状态常量/锁、`completeUnreceivedAfterSaleRefund`、`hasActiveAfterSale`、取消前校验）、`Config/WebMvcConfig`（注释说明）、`src/main/resources/application.yaml`（`app.after-sale.policy-version`）。
- SQL：`docs/sql/after_sale.sql`。
- 前端新增：`js/components/AfterSaleForm.js`、`js/components/AfterSalePanel.js`；修改：`index.html`、`js/api.js`、`js/router.js`、`js/components/Me.js`、`js/components/OrderDetail.js`、`js/components/HelpCenter.js`、`css/pages.css`。

### 8. 订单情况随售后更新（2026-12-21，保留履约状态 + 独立售后摘要）

- **数据模型选择**：用户确认保留订单履约状态 `orders.status`（待支付/待发货/待收货/已完成/已取消），在订单列表/详情 VO 增加售后摘要字段，避免把售后状态揉进履约状态机；已完成退款/退货后订单 `status` 仍为已完成，但订单的售后状态明确显示已退款/已退货退款。
- **订单 VO 新增字段**（`OrdersVO`、`OrderListItemVO`、`OrderDetailVO`，`/api/orders*` 与 `/internal/orders*` 同步）：
  - `afterSaleStatus`：当前/最近有效售后单状态码（`PENDING_REVIEW/APPROVED/RETURNING/COMPLETED`），无有效售后为 null；
  - `afterSaleStatusText`：展示文案：`售后待审核` / `退货待寄回` / `退货中` / `已退款`（仅退款完成）/ `已退货退款`（退货退款完成）；
  - `afterSaleType`、`afterSaleTicketNo`；
  - `afterSaleActive`：是否存在进行中的售后（`PENDING_REVIEW/APPROVED/RETURNING`）。
- **聚合实现**：`AfterSaleRepository.findLatestRelevantByOrderNos` 一次批量查询（进行中优先 > 最近 COMPLETED，REJECTED/CANCELLED 不进入订单摘要，订单恢复为无售后）；`OrdersRepository.fillAfterSaleSummaries` 在 `getTrueOrdersVO`（详情/单动作返回）与 `OrdersServiceImpl.getOrders`（列表）统一补齐；`AfterSaleStatus.displayText(afterSaleType)` 提供文案；`AfterSaleType` 保留在订单摘要供前端/Agent 判断。
- **冲突操作保护**：`OrdersRepository.cancelOrders` / `shipOrders` / `receiveOrders` 都检查 `hasActiveAfterSale(orderNo)`，存在进行中售后抛 `AFTER_SALE_IN_PROGRESS(40017)`，消息分别说明暂不能取消/发货/确认收货；前端 `OrderPanel` 隐藏取消和确认收货按钮、`OrderDetail` 禁用取消并隐藏申请售后。
- **前端**：`api.js` 的 `mapOrder` 映射五个售后摘要字段；`OrderPanel` 在履约状态旁展示 `as-tag` 售后状态标签并按 `afterSaleActive` 控制操作按钮；`OrderDetail` 头部展示售后状态标签，`hasActiveAfterSale` 优先读取后端 `afterSaleActive`；`pages.css` 增加 `.od-as`。
- **Agent 同步**：`/internal/orders` 列表与 `/internal/orders/{orderNo}` 详情已带出上述字段；Python `tools.list_my_orders/get_order_detail` 原样走内部接口，Responder prompt 升 `responder_v6`，要求订单类回答如实转述售后状态、进行中时说明暂不能取消/确认收货并引导「我的-我的售后」，不得输出字段名；Python 另新增 `list_my_after_sales` / `get_after_sale_detail` 消费 `/internal/aftersales*`，并从 `afterSaleActive` 接入 `AS-003` 预检规则。
- **政策版本对齐（2026-12-21 后续）**：Python 政策升 `2026-12-21.1` 并新增 `AS-003`（`order.after_sale_active == true` 时预检拒绝重复申请；fact 来自 Java `afterSaleActive`）；Java `application.yaml` 与 `AfterSaleServiceImpl` 默认 `app.after-sale.policy-version` 同步为 `2026-12-21.1`，旧售后单保留各自 `policyVersion` 审计值。
- **验证**：`AfterSaleServiceIntegrationTest` 13/13 通过、Java 全量测试套件 22/22 通过（含 `SeckillCompletionIntegrationTest` 4、`PythonAgentStreamTest` 4、上下文 1）；前端改动 JS `node --check` 通过；Python `test_after_sale_policy.py` 通过（新增 responder_v6 断言、售后进度工具断言、AS-003 断言与 Policy Regression 24 cases 断言）；Python 全量测试通过（含真实 Postgres checkpointer 测试）；Python 侧 Policy Regression 见 agent-service 仓 §3.10（订单级规则 24 cases；多次部分售后/累计数量由本仓 Java 集成测试覆盖）。

---

## 十七、秒杀补齐：结果查询/提交页轮询 + 模拟支付 + 售后退款 + Outbox + 指标告警（2026-12-21）

### 1. 目标与边界

- 提交结果查询：新增用户端活动列表、资格结果查询，提交页在受理后按 1s×3 次轮询；超过 3 秒仍 PROCESSING 时提示「处理中，请稍后查看」，由用户手动复查；`sessionStorage` 保存本次 attempt，刷新后可手动查询。
- 支付：用户点击「确认支付」即视为支付成功并完成入账（不接真实支付渠道）。复用原支付回调领域逻辑 `OrdersRepository.confirmSeckillPayment`，固定流水号 `MOCKPAY-<orderNo>` 保证重复点击幂等；写 `paid_at/payment_no`、`待支付→待发货`、`sales_counted=1`、销量与 `order.paid` 事件。
- 秒杀售后：在原售后子系统上仅放开「已支付秒杀单的整单仅退款」；退款由 `SeckillRefundService` 完成 `products.stock +1`、`seckill_activity_product.carve_stock -1`、`products.sales -1`、订单 `已取消 + sales_counted=0`、资格 `status=4`、`REFUND_RETURN` 台账（幂等键 `REFUND:<orderNo>`）、`order.refunded` Outbox 事件；资格不恢复且不可再次购买。
- Redis 槽位：退款提交后 `S|orderNo`（或异常时的 `P|qualId`）投影为 `R|orderNo`；受理 Lua 读到 `R|` 返回 `REFUNDED`，提交接口展示「订单已退款，不可再次购买」。
- Outbox：新增 `order.paid`、`order.refunded`；秒杀 `order.created` 在落单消费者事务内写入、`order.canceled` 在统一释放关待支付单时写入；通知/搜索/Agent 上下文消费者同步识别四类事件。
- 指标告警：新增提交/支付/释放/退款/对账计数器和 DB 瞬时 Gauge；管理端新增 `GET /api/admin/seckill/monitor/overview`；新增 `/admin/seckill.html` 指标告警面板；告警巡检只在状态变化时输出日志；Actuator 暴露 `health,info,metrics`。

> 未改表结构：复用原 `seckill_*`、`orders`、`after_sale_*`、`outbox_event` 字段；`REFUND_RETURN`、资格 `status=4` 均为原设计预留口径。

### 2. 接口与代码接入

| 能力 | 接口/类 | 与原有代码的关联 |
|---|---|---|
| 活动展示 | `GET /api/seckill/activities`，`SeckillController` → `SeckillCatalogService` → `SeckillCatalogRepository` | 只读联表 `seckill_activity/seckill_activity_product/products`；活动池库存从原 Redis repository best-effort 读取，Redis 不可用本页降级为 null，不阻塞列表 |
| 结果查询 | `GET /api/seckill/activities/{activityId}/products/{productId}/qualifications/{qualificationId}`，`SeckillResultService` | 以 DB 资格为权威（0 处理中/1 成单/2 失败/3 释放/4 退款）；DB 未落资格时用原 Redis 用户槽位/`inflight-data` 确认当前用户在途；校验 activity/product/user 归属，不泄露他人资格 |
| 提交响应 | `VO/SeckillSubmitVO` 增加 `activityId/productId`；`SeckillAdmissionServiceImpl` 补齐 `REFUNDED` 分支 | 原受理 Lua 返回 `REFUNDED|<orderNo>` 时映射为失败，前端提示不可再次购买；其余受理结果不变 |
| 模拟支付 | `POST /api/orders/{orderNo}/pay`，`OrdersController` → `SeckillPaymentService.mockPay` | 校验 JWT 用户与订单归属/秒杀类型；已支付返回 `ALREADY_PAID`，否则生成固定流水号调用原 `confirmSeckillPayment`；关单后迟到的支付仍按原逻辑返回 `LATE_PAYMENT_REFUND` |
| 售后退款 | `AfterSaleServiceImpl.apply/approve` 放开秒杀 `REFUND_ONLY`；`SeckillRefundService` | 申请入口拒绝秒杀 `RETURN_REFUND` 并要求已支付；审批时先锁 `seckill_activity` 再锁订单/资格（与统一释放同锁顺序）；`completeRefundOnly` 仍复用原售后单收尾；普通订单退款路径不变 |
| 对账公式 | `SeckillReconcileRepository.countPaidOrders` | 增加 `o.status <> '已取消'`，使已退款订单不再占用活动池公式；`carve_stock` 与 `REFUND_RETURN` 台账同步减少，活动池期望值仍为 `carve - pending - paid - inflight` |
| Outbox | `OutboxEventTypes`、`OrdersRepository.appendSeckillOrderEvent`、三个消费者 | 事件与订单/资格/库存/台账同事务；消费者只加事件类型和文案分支，原有事件契约字段只增不删（新增 `orderType/status`） |
| 指标 | `Service/SeckillMetrics`、各 Service `MeterRegistry`、`SeckillMonitorService`、`SeckillAlertScheduler` | 复用原 Micrometer/Actuator 基础设施；`outbox.backlog` 等既有指标保留；管理接口在原有 JWT + `X-Admin-Token` 双重拦截下 |
| 前端 | `SeckillView.js` + `api.js/store.js/router.js/app.js/index.html`、`OrderPanel/OrderDetail/AfterSaleForm`、`admin/seckill.html` | 提交页在受理后轮询并保存 attempt；订单列表/详情增加模拟支付按钮；售后弹窗对秒杀单固定整单仅退款；管理员面板需已登录 JWT + 手填 X-Admin-Token |

### 3. 关键行为与边界

1. **结果查询状态**：`PROCESSING` 只表示已受理未落终态；`SUCCESS` 返回已有订单号与支付截止时间；`FAILED` 返回原因为 `SYSTEM_BUSY/ACTIVITY_ENDED/PAY_TIMEOUT/USER_CANCEL/ACTIVITY_END/REFUNDED` 等并映射现有文案（超时/取消保留「资格已恢复，可重新抢」，退款为「订单已退款」）。查询只读，不触发订单/库存变更。
2. **模拟支付语义**：点击确认后订单进入「待发货」并计销量，流水号/支付时间落库；当前没有真实资金账户，日志记录模拟转账金额用于演示审计。重复点击幂等，不重复计销量/写事件。
3. **退款口径**：仅已支付（`paid_at` 非空）且状态为待发货/待收货/已完成（已完成需在签收 7×24h 内）的秒杀单可申请；仅支持整单仅退款，已完成秒杀单也不能走退货退款。库存回商品库存，不回活动池；资格 `status=4` 且 `active_flag` 仍占用，不能再次购买。退款不改 `paid_at/payment_no`，保留支付审计。
4. **幂等/并发**：退款台账唯一键 `REFUND:<orderNo>`；重复审批/重复调用退款服务幂等跳过；订单行/资格/活动行锁与释放任务串行化；`REFUND_RETURN` 台账与 `carve_stock` 同事务。
5. **Outbox 异步**：秒杀事件继续走既有 `in-process` / `kafka` 两种投递模式；订单事务不直接调用通知/搜索；事件失败由原 OutboxRelay 重试/DLQ 承接。
6. **告警**：`seckill.activities.active/frozen`、`seckill.orders.pending_payment/expired_pending`、`seckill.reconcile.open_diffs` 为 DB 瞬时 Gauge；OPEN 对账差异、冻结活动、超时未关闭待支付单、Outbox 积压 >100、failed/dlq 类计数器非零会出现在 `alerts`。外部告警渠道未接入，面板/日志/Actuator 为当前可见入口。

### 4. 验证结果

- `mvnw.cmd -o -q test` 全量 Java 测试通过：`AfterSaleServiceIntegrationTest` 13、`SeckillCompletionIntegrationTest` 4、`PythonAgentStreamTest` 4、`SalesWIthAgentApplicationTests` 1，共 22 个用例，0 failure / 0 error。
- 新增 `SeckillCompletionIntegrationTest`（真实本地 MySQL，`@Transactional` 回滚，4 个用例）：模拟支付幂等 + 结果查询 + 归属校验；秒杀售后退款全流程（库存/销量/carve/资格4/REFUND_RETURN 台账/order.refunded/重复退款幂等/结果查询/售后摘要/对账 paidOrders 归零）；已完成秒杀单仅退款允许、退货退款拒绝；监控概览接口服务层返回计数与告警列表。
- 改动/新增前端 JS 全部 `node --check` 通过；`target/classes` 已包含 `SeckillView.js`、`admin/seckill.html`、`seckill_slot_refunded.lua`。
- 应用上下文可启动，Actuator 日志确认暴露 3 个端点（health/info/metrics）。

### 5. 未验证 / 后续事项

- 本机 Redis 6379、Kafka 9092 未运行：未验证真实 Redis 上 `seckill_accept.lua` 的 `R|` 分支、`seckill_slot_refunded.lua` 的槽位 TTL 与退款投影、活动列表 Redis 库存读取、Stream/Kafka 端到端；退款 afterCommit 的 Redis 槽位投影失败只告警，不回滚已提交 DB（需后续对账/修复任务兜底）。
- 未接真实支付渠道/退款渠道；模拟支付仅记录订单状态与流水并写日志，不代表真实资金清算；退款仍走原售后管理员审批流程（`POST /api/admin/aftersales/{ticketNo}/approve`）。
- 未做真实浏览器端到端点击联调；前端仅语法/静态资源与组件逻辑检查，需在运行中的应用里验证提交页轮询、确认支付按钮、售后弹窗与管理员面板。
- 告警只提供面板、日志和管理接口，未接入钉钉/企业微信/Alertmanager 等外部渠道；当前 counters 为进程内累计值，重启归零，生产应接集中式指标存储。

---

## 十八、首页「限时秒杀」购买入口补齐（2026-12-21）

### 1. 问题原因

- 首页原「限时秒杀」区块读取的是旧商品接口 `GET /api/products/flash` 返回的 `products.flash_*` 字段（`Store.flash`），卡片点击只跳商品详情，没有调用新秒杀活动接口，也没有购买按钮；
- 新秒杀系统已有 `GET /api/seckill/activities` 与 `#/seckill` 提交页，但首页区块没有接入它们，因此用户在首页看到「限时秒杀」时找不到抢购入口。

### 2. 改动

| 文件 | 改动 |
|---|---|
| `static/js/components/HomeView.js` | 新增 `loadSeckill()`，用户已登录时调用 `API.getSeckillActivities()`，把真实秒杀活动商品展平为首页秒杀列表（最多 5 个）；每个真实秒杀商品显示活动名、状态、活动池库存、距离开始/结束时间，并增加 `立即抢购` 按钮；点击后校验登录、写入 `Store.seckillFocus` 并跳转 `#/seckill`；无真实活动时保留旧 `flash` 展示，但在标题区增加 `进入秒杀专区`，旧卡片也增加入口按钮 |
| `static/js/components/SeckillView.js` | 新增 `focusKey` 与 `applyFocus()`：从首页跳入后定位并高亮对应活动商品，滚动到可视区域；只定位不自动提交，仍需用户选择地址并点击抢购按钮 |
| `static/js/store.js` | Store 增加 `seckillFocus`，用于首页到提交页的一次性商品定位，不持久化、不承载业务状态 |
| `static/css/pages.css` | 增加首页秒杀入口按钮 `.sk-entry`、秒杀卡片状态/时间行 `.sk-line/.sk-state`、卡片购买按钮和 `.sk-focus` 高亮样式 |

### 3. 行为说明

- 首页「限时秒杀」优先展示新秒杀系统中真实活动商品（活动状态以服务端时间为准）；在活动进行中、未冻结且活动池库存未耗尽时按钮为「立即抢购」，未开始显示「未开始」，冻结显示「活动已停止」，已结束/抢光对应禁用；
- 点击「立即抢购」只负责导航和定位活动商品，真正创建资格仍走 `POST /api/seckill/activities/{activityId}/products/{productId}/orders`，库存/资格/防重复仍由服务端 Lua 与数据库判定；
- 如果后台尚未创建进行中的秒杀活动，首页退回旧 `products.flash` 商品展示；此时卡片只提供「进入秒杀专区」入口，不会把旧 flash 商品伪装成新秒杀活动。管理员需先通过秒杀管理接口创建并预热活动，首页才会出现真实活动的「立即抢购」按钮；
- 未登录用户点击入口会先走现有 `Auth.require()` 登录流程；首页加载秒杀活动仅在已登录时请求，避免未登录访问受保护接口触发额外 401。

### 4. 验证与未验证

- 修改的 `HomeView.js`、`SeckillView.js`、`store.js` 均通过 `node --check`；`mvnw.cmd -o -q -DskipTests compile` 通过，最新静态资源已复制到 `target/classes/static`。
- 未做真实浏览器点击联调；需要在运行中的应用里验证：登录 → 后台创建进行中的秒杀活动 → 首页显示真实活动并出现「立即抢购」→ 跳转提交页后目标商品高亮 → 选择地址 → 点击抢购并轮询结果。

---

## 十九、管理员控制台（2026-12-21）

### 1. 本轮顺序与范围

- 先落地管理员前端页面与前端 API 客户端，再补齐前端依赖的缺失后端接口；
- 范围限定为秒杀管理 + 售后审核 + 监控告警，不包含整个商城的商品/订单/优惠券后台；
- 认证：本节最初沿用商城用户 JWT + 共享 `X-Admin-Token`；**后续第二十节已升级为独立管理员账号 admin_user + typ=ADMIN JWT，旧的 X-Admin-Token 已从代码和配置移除**；
- 本节未新增数据库表/字段；独立管理员账号表与登录接口见第二十节。

### 2. 前端页面与接口客户端

| 文件 | 内容 |
|---|---|
| `static/admin/index.html` | 管理控制台壳页面，加载 Vue 3 全局构建和控制台脚本 |
| `static/admin/admin.css` | 控制台布局、表格、表单、弹窗、状态徽标、移动端适配 |
| `static/admin/api.js` | 本节最初为 `Authorization: Bearer <sg_token>` + `X-Admin-Token`；第二十节已改为管理员 JWT（`sg_admin_jwt`）并新增管理员登录/当前身份/登出方法；活动列表/详情/创建/冻结/解冻/调库存、对账/差异/处理、售后列表/详情/审核/确认退货等方法保持不变；`AdminUtil` 提供时间/JSON/数字格式化 |
| `static/admin/app.js` | 控制台壳：登录门禁、`#dashboard/#activities/#reconcile/#aftersales` 路由、全局 toast、页面组件注册；第二十节已改为独立管理员登录态校验与退出 |
| `static/admin/components/dashboard.js` | 运行概览：统计卡片、告警、计数器表、自动刷新 |
| `static/admin/components/activities.js` | 活动列表/筛选/分页、创建活动（商品选择、时间、秒杀价、库存、限购）、活动详情、冻结/解冻确认、库存调整、手动对账；产品名/规格/库存与 Redis 活动池展示 |
| `static/admin/components/reconcile.js` | 单活动触发对账、差异列表筛选、期望/实际 JSON 证据查看、人工标记 FIXED |
| `static/admin/components/aftersales.js` | 售后列表/筛选/分页、详情、商品与自述事实、同意/拒绝/确认收货；秒杀订单仅退款审核提示不可再次购买 |
| `static/admin/seckill.html` | 旧指标页已改为跳转到 `/admin/index.html#dashboard` 的兼容入口 |
| `static/admin/components/...` | 各页面通过现有 `/api/admin/seckill/**`、`/api/admin/aftersales/**` 接口工作；活动创建页的商品下拉复用 `GET /api/products` |

### 3. 前端依赖的后端补齐

- 新增 `GET /api/admin/seckill/activities?page=&size=&status=&keyword=`：
  - `SeckillAdminController.listActivities` → `SeckillAdminService.listActivities`；
  - `SeckillAdminRepository.countActivities/findActivityIds` 使用占位符拼接状态/名称筛选，按 id 倒序分页；
  - 列表完全不读取 Redis 活动池库存，避免 Redis 故障拖慢管理列表；活动详情仍通过 `getActivity` best-effort 读取 Redis，读取失败只把该字段降级为 null。
- 扩展 `SeckillAdminRepository.ActivityProductAdminRow`、`SeckillActivityProductAdminVO`：
  - 活动商品查询 LEFT JOIN `products`，返回 `productName/productSpec/productStock`；
  - 修复活动详情/列表商品显示只依赖商品 ID 的问题；库存锁查询仍只锁活动商品行，不额外锁商品行。
- 活动列表 VO 仍复用 `SeckillActivityAdminVO`；`PageResult` 复用现有分页结构。
- 现有创建/冻结/解冻/调库存/对账/差异处理/售后审核接口直接复用，没有重复实现业务规则。

### 4. 管理员前端能力边界与注意

- 当前控制台可完成（在第二十节升级后）：管理员独立账号登录 → 查看概览 → 创建/预热活动 → 查看详情与商品库存 → 冻结/解冻 → 调整库存 → 手动对账/查看差异/标记处理 → 售后审核/拒绝/确认收货；
- 管理员 JWT 存在浏览器 `sessionStorage.sg_admin_jwt`；不同标签页/浏览器需要重新登录；
- 高风险管理操作均带前端确认或二次弹窗；后端仍保留 requestId 幂等与审计；
- 尚未实现：细粒度 RBAC、活动编辑、管理员审计列表、管理员订单/资格/台账查询、告警历史/确认、外部告警渠道；独立管理员账号已在第二十节实现；
- 活动列表/创建页商品下拉依赖 `/api/products`，最多拉取前 200 条；商品很多时需要后续增加管理员专用商品分页查询接口。

### 5. 验证结果

- `mvnw.cmd -o -q test` 全量 Java 测试通过：`AfterSaleServiceIntegrationTest` 13、`SeckillCompletionIntegrationTest` 5、`PythonAgentStreamTest` 4、`SalesWIthAgentApplicationTests` 1，共 23 个用例，0 failure / 0 error；
- `SeckillCompletionIntegrationTest` 新增管理端活动列表用例：分页、状态/名称筛选、商品名/规格/商品库存映射、列表不读取 Redis 活动池库存、非法状态参数拒绝；
- `static/admin/**` 下 JS 全部 `node --check` 通过；`mvnw.cmd -o -q -DskipTests compile` 通过，最新静态资源已复制到 `target/classes/static/admin`；
- 未做真实浏览器点击联调；需在运行中的应用里用独立管理员账号登录后走一遍创建活动→首页购买→对账→售后审核链路（第二十节已替换旧 X-Admin-Token 方案）。

---

## 二十、独立管理员账号与用户/管理员登录分流（2026-12-22）

### 1. 设计目标

- 管理员使用独立账号，不再借用商城 `users` 账号；
- 用户与管理员共用登录入口页面，但通过「用户登录 / 管理员登录」明确分流；
- 用户登录成功进入商城 SPA；管理员登录成功进入 `/admin/index.html` 管理控制台；
- 管理员接口只接受管理员 JWT，用户接口只接受用户 JWT，彻底移除共享 `X-Admin-Token`。

### 2. 数据模型

新增迁移脚本 `docs/sql/admin_account.sql`（幂等，已在本机 MySQL 执行）：

- `admin_user`：`id`、`username` 唯一、`password_hash`（BCrypt）、`nickname`、`role_code`（默认 `SUPER_ADMIN`）、`status`（1 启用/0 禁用）、`last_login_at`、`created_at`、`updated_at`；
- 种子管理员：`admin / admin123456`（仅用于本地开发/首次初始化，生产必须更换或删除）；
- 不与 `users` 表共用 ID、手机号或密码字段；`admin_user` 中不存在普通用户注册入口。

### 3. 后端认证与 token 隔离

| 类/接口 | 作用 |
|---|---|
| `Entity/AdminUserEntity`、`Repository/AdminAccountRepository` | 查询管理员账号、更新最近登录时间 |
| `Service/AdminAuthService(+Impl)` | 管理员登录：查 `admin_user` + BCrypt 校验密码；状态禁用/账号不存在/密码错误统一返回「管理员账号或密码错误」；签发管理员 token；当前身份查询；登出写黑名单 |
| `Controller/AdminAuthController` | `POST /api/auth/admin/login`（公开）、`GET /api/admin/auth/me`、`POST /api/admin/auth/logout` |
| `Security/JwtTokenService` | 新增 claim `typ`：用户 token 为 `USER`、管理员 token 为 `ADMIN`；管理员 token 带 `role`；保留对无 `typ` 旧用户 token 的兼容 |
| `Interceptor/AdminAuthenticationInterceptor` | `/api/admin/**` 只接受 `typ=ADMIN` 且签名有效、未黑名单、管理员启用；把 adminId 写入 `UserContext` 供现有管理服务记录操作人 |
| `Interceptor/JwtAuthenticationInterceptor` | `/api/**` 用户接口遇到管理员 token 直接返回 401「请使用用户账号登录」 |
| `Config/WebMvcConfig` | `/api/admin/**` 从用户 JWT 拦截器排除，由管理员拦截器单独处理；`/api/auth/admin/login` 公开 |
| `application.yaml` | 移除 `app.seckill.admin-token` 配置（原 `X-Admin-Token` 方案废弃） |

鉴权边界：

```text
用户登录 POST /api/auth/login       -> 用户 JWT typ=USER  -> 只可访问 /api/**（非 admin）
管理员登录 POST /api/auth/admin/login -> 管理员 JWT typ=ADMIN -> 只可访问 /api/admin/**
```

管理员接口需要 Redis 校验 JWT 黑名单；Redis 未运行时管理员登录接口本身可用，但进入控制台后 `/api/admin/auth/me` 及管理接口会失败。

### 4. 用户登录安全修复

原 `LoginRepository.login` 只查询手机号是否存在，未校验密码；本轮改为：

- 回表读取 `users.password`（BCrypt）；
- `passwordEncoder.matches` 校验失败或账号不存在统一抛「手机号或密码错误」；
- 成功后才签发 `typ=USER` token。

### 5. 前端登录与页面分流

- `static/js/components/LoginView.js`：
  - 顶部增加「用户登录 / 管理员登录」切换；
  - 用户登录保留手机号/密码、注册、验证码等原有逻辑，成功后 `go('#/')` 进入商城；
  - 管理员登录使用独立账号/密码表单，成功后 `Auth.adminLogin` 写入 `sg_admin_jwt`/`sg_admin_info`，整页跳转 `/admin/index.html`。
- `static/js/api.js`、`static/js/store.js`：
  - 新增 `API.adminLogin` 与 `Auth.adminLogin`；
  - 401 处理排除 `/auth/admin/login`，避免管理员密码错误触发用户登出。
- `static/admin/api.js`：
  - 只读取 `sg_admin_jwt`，请求头只带 `Authorization: Bearer <adminJwt>`；
  - 新增管理员 `login/me/logout`；
  - 删除 `X-Admin-Token`、`sg_admin_token` 逻辑。
- `static/admin/app.js`：
  - 管理控制台门禁改为校验 `sg_admin_jwt`，启动时调用 `/api/admin/auth/me` 验证管理员账号仍启用；
  - 登录表单改为管理员账号/密码；
  - 顶栏显示当前管理员昵称/角色，提供「退出管理员登录」；
  - 不再要求填写共享管理员令牌。
- `static/admin/seckill.html`：旧指标页改为跳转到新版控制台。
- `static/css/pages.css`：增加登录页用户/管理员切换样式；`static/admin/admin.css` 增加管理员身份显示样式。

### 6. 验证结果

- 全量 `mvnw.cmd -o -q test` 通过：共 34 个 Java 测试用例，0 failure / 0 error：
  - `AdminAuthIntegrationTest`：3（种子管理员 BCrypt 登录、管理员 token 声明、错误密码/不存在账号统一拒绝、当前身份、用户 token 非管理员 token、用户登录密码校验）
  - `AuthInterceptorTest`：4（管理员拦截器接受管理员 token 并写入 adminId、拒绝用户 token、拒绝缺失头/禁用管理员、用户拦截器拒绝管理员 token）
  - `AfterSaleServiceIntegrationTest`：17
  - `SeckillCompletionIntegrationTest`：5
  - `PythonAgentStreamTest`：4
  - `SalesWIthAgentApplicationTests`：1
- 登录页、管理控制台及既有组件的 JS 全部 `node --check` 通过；修改的 Vue 模板通过编译器模板校验；
- `mvnw.cmd -o -q -DskipTests compile` 通过，最新静态资源已复制到 `target/classes`；
- 未做真实浏览器点击联调；需在运行中的应用里验证：用户登录进入商城、管理员登录进入控制台、管理员刷新/退出、用户 token 访问 `/api/admin/**` 被拒绝、管理员 token 访问用户接口被拒绝（后两项已用拦截器单元测试覆盖）。

### 7. 尚未实现 / 后续

- 管理员账号增删改、修改密码、重置密码界面/接口；目前通过 `docs/sql/admin_account.sql` 初始化一个管理员，后续可补管理员管理页；
- 细粒度角色权限（当前 `role_code` 仅存储与展示，未做接口级授权矩阵）；
- 管理员登录限流、验证码、密码复杂度校验、登录失败锁定；
- 独立管理员操作审计列表（现有秒杀审计仍保留 operatorId=adminId）；
- 生产环境必须修改默认管理员密码并移除默认种子账号风险。

---

## 二十一、重复抢购已有成功订单的前端错误提示修复（2026-12-22）

### 1. 问题现象

- 用户第一次抢购成功后，秒杀商品 `per_user_limit=1`；
- 用户再次点击同一活动商品，页面仍提示「抢购成功」；
- 实际没有生成新订单，原有订单仍在。

### 2. 根因

- 后端设计本身是正确的幂等行为：Redis 用户槽位为 `S|<orderNo>` 时，`seckill_accept.lua` 返回 `EXISTING_SUCCESS|<orderNo>`，不扣库存、不写新资格、不生成新订单；
- `SeckillAdmissionServiceImpl.existingSuccess` 返回 `state=SUCCESS`、`message=已有成功订单`、原订单号/支付截止时间；
- 前端 `SeckillView.js` 只判断 `state === 'SUCCESS'`，无论是否命中已有订单，都固定：
  - toast 提示「抢购成功，请尽快确认支付」；
  - 结果卡标题显示「抢购成功」；
  - 因此把“幂等命中已有订单”错误展示成了“本次抢购成功”。

### 3. 修复内容

#### 后端

- `VO/SeckillSubmitVO` 新增：
  - `existingOrder`：本次提交是否命中的是用户已有成功订单；
  - `orderStatus`：原订单/新订单当前履约状态（待支付/待发货/待收货/已完成等）。
- `SeckillAdmissionServiceImpl.existingSuccess`：
  - 设置 `existingOrder=true`；
  - 文案改为「您已抢购过该商品，已有成功订单，请勿重复抢购」；
  - 带回原订单号、支付截止时间、资格 id、订单状态；
  - Lua `EXISTING_SUCCESS` 仍然不扣库存、不生成新订单，幂等语义不变。
- `SeckillResultServiceImpl.success` 也带回订单状态，但明确 `existingOrder=false`（结果轮询是当前资格订单结果，不是重复提交命中原订单）。

#### 前端

- `api.js` 的 `mapSeckillResult` 映射 `existingOrder`、`orderStatus`；
- `SeckillView.js`：
  - `newAttempt` / `updateAttempt` 保存 `existingOrder`、`orderStatus`；
  - 提交返回 `SUCCESS + existingOrder=true` 时，toast 改为「您已抢购过该商品，已展示原订单，不能重复抢购」；
  - 结果卡标题按类型显示：
    - 新抢到：`抢购成功`；
    - 命中已有订单：`已抢购过`；
  - 命中已有订单时展示原订单号、订单状态和「查看已有订单」按钮；如原订单仍待支付，才显示支付截止时间；已支付/已发货等不再显示“请在…前支付”；
  - 新抢到的成功订单仍保留支付截止时间与「查看订单 / 去支付」；
  - `sessionStorage` 中保存的 attempt 也会保留 `existingOrder`，刷新页面后仍显示“已抢购过”。

### 4. 验证结果

- 新增 `SeckillAdmissionExistingOrderTest`（Mockito 单元测试，不依赖 Redis）：
  - 模拟 Redis 返回 `EXISTING_SUCCESS|SKOLD001`，断言 `state=SUCCESS`、`existingOrder=true`、原订单号/资格 id/订单状态、提示文案包含“请勿重复抢购”；
  - 模拟 `ACCEPTED`，断言 `state=PROCESSING`、`existingOrder=false`。
- `SeckillCompletionIntegrationTest` 5 个用例继续通过；全量 Java 测试 36 个用例全部通过（`AdminAuthIntegrationTest` 3、`AfterSaleServiceIntegrationTest` 17、`PythonAgentStreamTest` 4、`AuthInterceptorTest` 4、应用上下文 1、`SeckillAdmissionExistingOrderTest` 2、`SeckillCompletionIntegrationTest` 5）；
- `SeckillView.js`、`api.js` 通过 `node --check`，Vue 模板编译检查通过（新增 existingOrder 条件分支）；
- 未做真实浏览器重复点击联调；需要重启/重新编译应用后确认第二次点击只显示“已抢购过”和原订单，不出现“抢购成功” toast/标题。

---

## 二十二、P0：售后只读预检支撑接口 + 政策口径对齐（2026-12-22）

### 1. 目标与边界

- 用户要求实现 P0 ①售后回答硬校验、②预检支持商品行/数量/金额、③政策 RAG 真实索引与 E2E，明确不做 ④RAG/planner 路由评测集；预检粒度选择「Java 提供只读预检支撑接口」。
- 分工：订单/商品行事实、可退数量、累计占用、整单/部分规则与金额试算由 Java 权威计算；政策条款/判定解释、售后回答硬校验与 RAG 由 Python 承担；不开放 Agent 代提交/代审核/代填物流接口。
- 本接口只读：`@Transactional(readOnly = true)`，不加锁、不创建/修改售后单、库存、优惠券、订单或 Outbox；预检结果仍是 advisory，最终以用户真实提交售后时的加锁/幂等/状态机校验为准。

### 2. 新增接口与数据契约

- 新增 `POST /internal/aftersales/precheck`（`InternalAfterSaleController`，鉴权沿用 `X-Internal-Token + X-User-Id` / `PythonAgentInterceptor` / `UserContext`），请求 `AfterSalePrecheckDTO`：
  - `orderNo`（必填，归属校验失败抛 40006）；
  - `afterSaleType`（`REFUND_ONLY` / `RETURN_REFUND` / `EXCHANGE`；`EXCHANGE` 由规则元数据 AS-002 判定不支持，见第二十七节）；
  - `items`（可选）：`AfterSalePrecheckItemDTO{orderItemId?, productId?, spec?, quantity}`；优先 `orderItemId`，缺失时用 `productId(+spec)` 在订单行内解析，多候选/不存在/数量非法返回 40016。
- 返回 `AfterSalePrecheckVO`：
  - 订单事实：`orderNo/status/orderType/receiveTime/paidAt/afterSaleActive/afterSaleType/policyVersion`；
  - `fullOrderRequired`（秒杀或非已完成订单必须整单）、`itemsProvided`、`fullOrderAutoSelected`；
  - `itemsValid`（null=未做商品行校验；true/false=校验结果）、`itemErrorCode`、`itemErrorMessage`；`applyAmount`（所选商品行预检可退金额）；`maxRefundAmount`（已完成普通订单未指定 items 时按剩余可退数量估算的最大可退金额）；
  - `items`：每行 `orderItemId/productId/productName/spec/price/purchasedQuantity/usedQuantity/availableQuantity/requestedQuantity/refundAmount`。
- 未传 `items` 时的行为：待发货/待收货/秒杀订单自动按整单试算（仅有的合法申请方式，返回整单 `applyAmount`）；已完成普通订单不自动选行，返回每行可退数量与 `maxRefundAmount`，最终金额待调用方选择商品行/数量后确定。
- 新增文件：`DTO/AfterSalePrecheckDTO`、`DTO/AfterSalePrecheckItemDTO`、`VO/AfterSalePrecheckVO`、`VO/AfterSalePrecheckItemVO`；`Service/AfterSaleService` 增 `precheck`；`Service/Impl/AfterSaleServiceImpl` 实现；`Agent/AgentController/InternalAfterSaleController` 增 POST `/precheck`。

### 3. 与已有 `apply` 的关系（避免口径漂移）

- 原 `apply` 中“商品明细读取 → 数量校验（整单必须全行/全量；已完成普通订单按 `usedQuantities + requested <= purchased`）→ 折扣分摊/行退款金额/合计计算 → 构造 `AfterSaleItemEntity`”抽取为私有 `evaluateItems` + `calculateItems`，`apply` 与 `precheck` 共用：
  - 整单/待发货/待收货/秒杀（含已完成秒杀）必须选择全部订单行且数量等于购买数量，否则 40016「未发货/待收货订单仅支持整单申请仅退款」；
  - 已完成普通订单保留原分摊折扣、按行数量比例、`RoundingMode.HALF_DOWN` 口径；
  - 累计占用查询仍为 `AfterSaleRepository.getUsedQuantitiesByOrderItem`（进行中/已完成售后单都计入），保证部分售后后预检与提交一致；
  - `getOrdersItems` 与用量查询在原 `apply` 锁单后使用，在 `precheck` 只读事务中使用；预检不做 `lockOrder`、不做幂等键检查与状态写入。
- 按当前 Java 售后口径（2026-12-21 秒杀补齐）同步：已支付秒杀订单仅支持整单仅退款（待发货/待收货无时限；已完成需在 `receive_time + 7×24h` 内），不支持退货退款，退款后资格不恢复；但秒杀预检只计算订单事实/商品行，不执行提交时的活动资格/退款台账副作用。
- 政策版本：`app.after-sale.policy-version` 默认值在 `application.yaml` 与 `AfterSaleServiceImpl` 由 `2026-12-21.1` 升为 `2026-12-21.2`，与 Python `after_sale_policy.yaml` 对齐（覆盖 §8 中旧版本记录）；旧售后单保留各自 `policyVersion` 审计值。

### 4. 测试与验证

- `AfterSaleServiceIntegrationTest` 新增 4 个真实 MySQL（事务回滚）用例：
  - `precheckAutoSelectsFullOrderAndComputesAmount`：待发货普通订单不传 items → `fullOrderRequired=true/fullOrderAutoSelected=true/itemsValid=true`，整单金额 190.00，行数量 2/2、可用 2；
  - `precheckPartialItemOnPendingOrderRejected`：待发货只退 1 件 → `itemsValid=false`、40016、消息含“整单”、`applyAmount=null`；
  - `precheckCompletedPartialAndCumulativeAvailableQuantity`：已完成普通订单不传 items 返回 `maxRefundAmount=100.00`；通过 `productId` 预检退 1 件返回 50.00；完成一笔部分退货后已占用 1、可用 1、最大可退 50；再退 2 件返回 40016「售后数量超过可申请数量」；
  - `precheckRejectsOtherUsersOrder`：越权订单 40006。
- 测试结果：`AfterSaleServiceIntegrationTest` **17/17**；`mvnw test` 全量 **36/36** 通过（`AdminAuthIntegrationTest` 3、`AfterSaleServiceIntegrationTest` 17、`PythonAgentStreamTest` 4、`AuthInterceptorTest` 4、应用上下文 1、`SeckillAdmissionExistingOrderTest` 2、`SeckillCompletionIntegrationTest` 5）。
- 真实联调（2026-12-22）：运行中的 Java `127.0.0.1:8080` 已暴露 `/internal/aftersales/precheck`；Python 服务 `8000` 以真实订单 `SG20261214191658787145`（用户 8，待发货普通单）调用整单预检返回 AS-201/金额 4088.00；同一订单传 `items=[{product_id:2, quantity:1}]` 返回 `itemsValid=false`/40016「未发货/待收货订单仅支持整单申请仅退款」；Python 工具最终决策覆盖为 ineligible/AFTER_SALE_ITEM_INVALID。Python 侧政策 RAG 已重建 `policies`（`2026-12-21.2`，13 chunk）并通过 SSE 真实问答验证，详见 Python 仓 `.docs/Agent-完成步骤清单.md` §3.10/§3.11。
- 未做：不提供 Agent 写接口；不做跨用户/并发的预检锁单（预检本质无锁；并发重复提交仍由 `apply` 的订单行锁 + 幂等键 + 活跃售后总量校验兜底）；真实浏览器前端售后流程未在本轮变更。

---

## 二十三、商城后台扩展与 RBAC（2026-12-22）

### 1. 本轮确认的产品决策

- 管理端由“秒杀管理后台”扩展为完整商城后台：商品、订单、优惠券、轮播图，同时保留秒杀活动/对账/售后模块。
- 管理员角色四类：
  - `SUPER_ADMIN` 超级管理员
  - `OPERATOR` 运营
  - `AFTER_SALE_REVIEWER` 售后审核
  - `MONITOR_VIEWER` 只读监控
- 存在 `OPEN` 对账差异时，**服务端强制禁止解冻活动**（前端同时禁用解冻按钮）。
- 允许管理员手动提前结束活动；复用统一活动结束释放链路，跳过 `end_at` 时间判断。
- 高风险操作采用**前端二次确认**：库存调整、冻结/解冻、提前结束、管理员禁用/重置密码、商品/优惠券/轮播图删除、订单发货、售后审核、对账差异 resolve 均需要确认弹窗。本轮未实现“双人复核”审批单流程。
- 超级管理员可在后台新增管理员、禁用/启用管理员、重置管理员密码；管理员首次登录**不强制改密**。
- 告警通知渠道：飞书群机器人（`FEISHU_WEBHOOK_URL`，可选 `FEISHU_WEBHOOK_SECRET` 签名）。

### 2. RBAC 权限矩阵

| 权限点 | SUPER_ADMIN | OPERATOR | AFTER_SALE_REVIEWER | MONITOR_VIEWER |
|---|---|---|---|---|
| 运行概览 `DASHBOARD_VIEW` | ✅ | ✅ | ✅ | ✅ |
| 活动查看 `ACTIVITY_VIEW` | ✅ | ✅ | ❌ | ✅ |
| 活动写操作 `ACTIVITY_MANAGE` | ✅ | ✅ | ❌ | ❌ |
| 对账查看 `RECONCILE_VIEW` | ✅ | ✅ | ❌ | ✅ |
| 对账写操作 `RECONCILE_MANAGE` | ✅ | ✅ | ❌ | ❌ |
| 售后查看 `AFTER_SALE_VIEW` | ✅ | ✅ | ✅ | ✅ |
| 售后审核 `AFTER_SALE_REVIEW` | ✅ | ❌ | ✅ | ❌ |
| 商品查看/管理 | ✅ / ✅ | ✅ / ✅ | ❌ / ❌ | ✅ / ❌ |
| 订单查看 `ORDER_VIEW` | ✅ | ✅ | ✅ | ✅ |
| 订单管理 `ORDER_MANAGE`（发货） | ✅ | ✅ | ❌ | ❌ |
| 优惠券查看/管理 | ✅ / ✅ | ✅ / ✅ | ❌ / ❌ | ✅ / ❌ |
| 轮播图查看/管理 | ✅ / ✅ | ✅ / ✅ | ❌ / ❌ | ✅ / ❌ |
| 管理员账号管理 `ADMIN_USER_MANAGE` | ✅ | ❌ | ❌ | ❌ |

实现方式：

- `Security/AdminPermission.java` 权限枚举；
- `Security/RequireAdminPermission.java` 注解，可放类或方法上；方法优先、类兜底；
- `Security/AdminPermissionChecker.java` 四角色权限矩阵；
- `AdminAuthenticationInterceptor` 在原有管理员 JWT/黑名单/启用状态校验后，根据 `HandlerMethod` 注解校验权限；**真实 HandlerMethod 未声明权限时默认拒绝（403）**，未知角色无法通过 `AUTHENTICATED`；非法权限返回 403「当前管理员角色无此操作权限」；
- 原有管理员接口全部补权限注解：
  - `SeckillAdminController`：概览 `DASHBOARD_VIEW`；活动查询 `ACTIVITY_VIEW`；创建/冻结/解冻/库存调整/手动结束 `ACTIVITY_MANAGE`；对账触发/差异处理 `RECONCILE_MANAGE`；差异查询 `RECONCILE_VIEW`；
  - `AdminAfterSaleController`：列表/详情 `AFTER_SALE_VIEW`；审核动作 `AFTER_SALE_REVIEW`；
  - `AdminAuthController`：`/me`、`/logout` 使用 `AUTHENTICATED`，仅要求有效管理员登录；
  - 新增商城后台接口分别使用 `PRODUCT_*`、`ORDER_*`、`COUPON_*`、`BANNER_*`、`ADMIN_USER_MANAGE`。
- 前端 `admin/app.js` 维护同一份角色权限矩阵的菜单/按钮显隐（最终以后端为准）；无权限的 hash 自动重定向到当前角色首个可用页面；操作按钮按权限隐藏；只读角色不显示任何写操作。

### 3. 管理员账号管理

- 新增 `AdminAccountController`（`/api/admin/users`，类级 `ADMIN_USER_MANAGE`）：
  - `GET /api/admin/users?page=&size=&keyword=&role=&status=`：分页列表，不返回密码哈希；
  - `POST /api/admin/users`：`username/password/nickname/role`，BCrypt 存储；用户名唯一、密码 8~72 位、角色必须为四类角色之一；
  - `POST /api/admin/users/{id}/status`：启用/禁用；不能禁用当前登录账号；至少保留一个启用的超级管理员；
  - `POST /api/admin/users/{id}/reset-password`：重置密码，BCrypt 存储；管理员首次登录不强制改密。
- 并发创建同名账号由 `admin_user.username` 唯一索引兜底并转换为业务错误“管理员账号已存在”。
- `AdminAccountRepository` 新增分页/搜索/插入/状态/重置密码/活跃超管计数。
- 前端新增「管理员账号」页面（仅超级管理员可见），含角色/状态筛选、新增弹窗、禁用/启用和重置密码二次确认弹窗。

### 4. 手动提前结束活动 + OPEN 差异门禁

- `SeckillReleaseService` 新增 `endActivityManually(long activityId)`；`SeckillReleaseServiceImpl` 抽出 `endActivityInternal(activityId, force)`：
  - 定时任务 `endActivity` 仍要求到达 `end_at`；
  - 管理员手动结束 `force=true` 跳过时间判断；
  - 两者共用同一套：锁活动 → Redis 活动池幂等回收 → DB 退回商品库存/写台账 → 关闭全部待支付订单 → 结束状态 CAS。
- `SeckillAdminService.endActivity(activityId, requestId, operatorId)`：
  - 写 `seckill_admin_audit`，动作 `END`，requestId 幂等重放；同一 requestId 用于其他活动/动作会拒绝；
  - 已结束活动再次手动结束不重复调用释放，只补审计并返回当前活动；
  - `SeckillAdminController` 新增 `POST /api/admin/seckill/activities/{activityId}/end`，权限 `ACTIVITY_MANAGE`。
- `SeckillAdminServiceImpl` 注入 `SeckillReconcileRepository`：
  - `unfreezeActivity` 在任何解冻动作之前检查 `countOpenDiffs(activityId) > 0`，存在 OPEN 差异直接抛业务错误“存在未处理的对账差异，禁止解冻活动”；该检查位于 requestId 重放之前，避免借历史 requestId 重放绕过；
  - `SeckillActivityAdminVO` 新增 `openDiffCount`；列表/详情统一返回；前端详情展示 OPEN 数量并在 >0 时禁用解冻按钮、同时显示提示。
- 前端活动详情新增「提前结束活动」按钮（仅 `activities.manage` 可见），二次确认文案明确会回收活动池、关待支付订单且不可恢复。

### 5. 商城后台模块（后端 + 前端）

#### 商品

- 后端：`AdminProductController` / `AdminProductService` / `AdminProductRepository` / `AdminProductDTO` / `AdminProductVO`：
  - `GET /api/admin/products`（分页、关键字、分类；`PRODUCT_VIEW`）
  - `GET /api/admin/products/{id}`（`PRODUCT_VIEW`）
  - `POST /api/admin/products`、`PUT /api/admin/products/{id}`、`DELETE /api/admin/products/{id}`（`PRODUCT_MANAGE`）
  - 校验名称/规格/分类/价格/库存/色相/图片地址长度；
  - 删除前检查 `order_items`、`cart_items`、`seckill_activity_product`、`reviews`、`favorites` 引用，有引用拒绝删除；
  - 新增/编辑/删除商品时同步维护 `product_search_doc` 搜索投影（upsert/delete），避免后台改价/改库存后 DB 搜索索引仍是旧值；订单链路仍由 Outbox `SearchIndexConsumer` 驱动；
  - 商品销量由订单/退款链路维护，后台不直接改销量；历史订单仍使用订单明细快照。
- 前端：`admin/components/products.js` 商品列表、搜索、分页、新增/编辑、删除二次确认。

#### 订单

- 后端：`AdminOrderController` / `AdminOrderService` / `AdminOrderRepository` / `AdminOrderVO`：
  - `GET /api/admin/orders`（分页；订单号模糊、用户 ID、状态、订单类型筛选；`ORDER_VIEW`）
  - `GET /api/admin/orders/{orderNo}`（订单、商品明细、收货地址快照、支付信息、售后占用摘要；`ORDER_VIEW`）
  - `POST /api/admin/orders/{orderNo}/ship`（`ORDER_MANAGE`，复用 `OrdersService.shipOrders` 的原状态机、行锁与“存在进行中售后禁止发货”校验）
  - 跨表查询 `after_sale_tickets.order_no` 时显式 `COLLATE utf8mb4_0900_ai_ci`，解决本地表间 collation 不一致导致的 SQL 1267。
- 前端：`admin/components/orders.js` 跨用户订单列表、详情弹窗、发货二次确认；存在进行中售后时隐藏/禁止发货并提示。

#### 优惠券

- 后端：`AdminCouponController` / `AdminCouponService` / `AdminCouponRepository` / `AdminCouponDTO` / `AdminCouponVO`：
  - `/api/admin/coupons` 列表、详情、新增、编辑、删除；权限 `COUPON_VIEW` / `COUPON_MANAGE`；
  - 校验名称、门槛、优惠金额（优惠金额不得大于门槛）、品类、有效天数、发放总量；总量不能小于已领取数量；
  - 已被用户领取的模板禁止删除，只能下架；
  - 前台 `CouponsRepository.listCoupons` 改为只查询 `status = 1`，使后台上架/下架真实影响用户可领取列表；领取/核销原子逻辑未变。
- 前端：`admin/components/coupons.js` 列表、筛选、新增/编辑、删除确认。

#### 轮播图

- 后端：`AdminBannerController` / `AdminBannerService` / `AdminBannerRepository` / `AdminBannerDTO` / `AdminBannerVO`：
  - `/api/admin/banners` 列表、详情、新增、编辑、删除；权限 `BANNER_VIEW` / `BANNER_MANAGE`；
  - 校验标题、跳转类型（CATEGORY/PRODUCT/COUPON/URL）、跳转目标、时间窗口（结束必须晚于开始）、启用状态；
  - 前台 `BannerRepository.getBanners` 补上 `enabled = 1` 并按 `sort, id` 排序；`BannerVO` 补 `bgColor` 返回，前端 mapBanner 的 `bg` 不再永远回退默认色。
- 前端：`admin/components/banners.js` 列表、新增/编辑（含开始/结束时间、启用、排序、图片地址）、删除确认。

### 6. 飞书告警

- 新增 `Service/FeishuAlertNotifier`：
  - 读取 `app.alert.feishu.enabled / webhook-url / secret / timeout-ms`；
  - 未配置 `FEISHU_WEBHOOK_URL` 时 `isConfigured()=false`，自动跳过，不影响本地开发/测试；
  - 配置后异步发送 `msg_type=text` 消息（`CompletableFuture.runAsync`），不阻塞告警巡检线程；网络异常只记录日志，不影响告警判定；
  - 配置 `FEISHU_WEBHOOK_SECRET` 时按飞书自定义机器人规则追加 `timestamp` 与 `sign`（HMAC-SHA256，key=`timestamp+"\n"+secret`，空消息体，Base64）；
  - 响应校验 `code=0`（或旧版 `StatusCode=0`）。
- `SeckillAlertScheduler` 在告警集合变化时调用：
  - 告警触发：`【秒杀告警】...`
  - 全部解除：`【秒杀告警恢复】当前秒杀告警已全部解除`
- `application.yaml` 新增 `app.alert.feishu.*`，环境变量：`FEISHU_ALERT_ENABLED`（默认 true）、`FEISHU_WEBHOOK_URL`、`FEISHU_WEBHOOK_SECRET`、`FEISHU_ALERT_TIMEOUT_MS`。

### 7. 验证结果

- 全量 Java 测试通过：**49 个用例，0 failure / 0 error**：
  - 原有用例保持通过：`AdminAuthIntegrationTest` 3、`AfterSaleServiceIntegrationTest` 17、`PythonAgentStreamTest` 4、`AuthInterceptorTest` 4、应用上下文 1、`SeckillAdmissionExistingOrderTest` 2、`SeckillCompletionIntegrationTest` 5；
  - 新增 `AdminRbacTest` 3：四角色权限矩阵、只读角色被方法权限 403、运营可创建商品但不能管理管理员账号；
  - 新增 `SeckillAdminPolicyTest` 3：OPEN 差异禁止解冻、手动结束调用统一释放并写 END 审计、END 请求重放幂等；
  - 新增 `FeishuAlertNotifierTest` 2：本地 HTTP Server 验证签名载荷、未配置 webhook 自动跳过；
  - 新增 `AdminMallServiceIntegrationTest` 5（真实 MySQL、测试事务回滚）：商品 CRUD/引用校验、优惠券 CRUD/门槛校验、轮播图 CRUD、订单列表/详情可读、管理员账号创建/禁用/重置密码/非法参数拒绝。
- 前端全部 admin JS 通过 `node --check`；全部 admin 组件与 `app.js` Vue 模板编译通过。
- 未做真实浏览器联调与真实 Redis/Kafka 环境验证；管理员业务接口（除登录接口外）依赖 Redis 黑名单校验，必须在 Redis 可用环境做端到端回归。

### 8. 本轮未实现/后续事项

- 未实现双人复核流程（本轮采用前端二次确认 + 后端幂等/权限门禁；如需双人复核，需要新增审批单表、状态机、双管理员确认与审计页面）。
- 未实现管理员修改自己密码的独立接口/页面；当前由超级管理员重置密码；首次登录不强制改密是按需求保留的现状。
- 商品/优惠券/轮播图未做图片上传，使用 URL 输入。
- 管理端订单本轮支持跨用户查询、详情与发货；没有新增管理员手动取消订单或后台支付/退款入口（售后审核仍走售后流程）。
- 未做管理员新商城操作（商品/订单/优惠券/轮播图/管理员账号）的统一审计查询页面；秒杀操作仍写 `seckill_admin_audit`，其他模块目前以操作日志为主。
- 登录限流/验证码/双人复核/MFA、RBAC 权限变更审批、管理端 E2E 自动化未实现。

---

## 二十四、可观测性跨服务 traceId 转发 + 政策治理 CI 配套（2026-12-22）

### 1. 目标与边界

- 用户要求补齐可观测性（指标、告警、与 Java traceId 跨服务关联）与政策版本治理（CI 版本同步/政策回归、冲突遮蔽分析、发布归档/灰度）。
- Java 侧只做跨服务 trace 传递所需的最小改动：`PythonAgentStream`、`PythonAgentReply` 两个 Agent 转发类把当前 MDC traceId 作为 `X-Request-Id` 传给 Python；**未改 Controller/Service 业务逻辑、未改数据库/表结构**。
- Java 不新增指标导出端；Python Agent 侧暴露 `/metrics` Prometheus 指标与 `/health/alerts` 进程内告警快照，Prometheus 规则在 Python 仓 `ops/observability/prometheus/agent_alerts.yml`。

### 2. Java 改动

- `Agent/PythonAgentStream.java`：构造 Python SSE 请求时读取 `MDC.get(TraceContext.MDC_KEY)`，非空时加 `X-Request-Id` 请求头；Python 入站中间件校验后写入 ContextVar，并在所有回调 Java `/internal/**` 时继续带同一个 `X-Request-Id`，Java `TraceIdFilter`（已存在）把该值写入 MDC 与响应头，从而串起“Java 网关请求 → Python parser/planner/executor/responder → Java 内部接口”的日志。
- `Agent/PythonAgentReply.java`：旧非流式 `/agent/chat` 转发同样按当前 MDC traceId 条件添加 `X-Request-Id`（RestClient `RequestBodySpec.header`）。
- `Agent/PythonAgentStreamTest.java`：新增 trace 头断言（测试中设置 MDC `trace-test-123`，断言 Python mock 收到的请求头等于该值）；`PythonAgentStreamTest` 4/4 通过。
- 说明：`TraceContext.HEADER` 既有值为 `X-Request-Id`，未新增/修改常量；Python 侧使用同一 header 名和相同的 `[A-Za-z0-9._-]{1,64}` 校验规则。

### 3. 政策治理 CI workflow（Java 仓）

- 新增 `.github/workflows/policy-governance.yml`：
  - 触发：`src/main/resources/application.yaml`、`AfterSaleServiceImpl.java` 变更的 push/PR，外加 daily schedule 与 `workflow_dispatch`；
  - checkout 当前 Java 仓 + 变量 `vars.AGENT_SERVICE_REPOSITORY` 指定的 Python `agent-service` 仓（可选 `AGENT_SERVICE_REF`，默认 `master`；私有仓用 `secrets.AGENT_SERVICE_TOKEN`）；
  - 安装 Python 依赖后运行 `python scripts/ci_policy_gate.py --java-root ../SalesWithAgent --eval-report ... --json-report ...`：解析 Python 政策 `policy_version` 与 Java `application.yaml`/`@Value` 默认值一致性，跑规则冲突/遮蔽分析，再以子进程调用 `scripts/eval_after_sale_policy.py` 跑 28 例政策回归，结果上传 artifact；
  - 未配置 `AGENT_SERVICE_REPOSITORY` 时输出 GitHub Actions warning，并跳过 Python 仓库 checkout/依赖安装/跨仓门禁/artifact 上传；Java 仓 checkout 仍完成，整体 check 不再因缺跨仓变量直接失败。配置变量后跨仓门禁自动启用；如需强制门禁，请在仓库 Settings → Secrets and variables → Actions → Variables 配置 `AGENT_SERVICE_REPOSITORY`（及可选 `AGENT_SERVICE_REF`），并在分支保护中把 `policy-governance` 设为必需检查。私有 Python 仓需配置 `AGENT_SERVICE_TOKEN`（需具备读取该仓库权限）。本次修复针对 2026-12-22 push 时因变量缺失导致的 `policy-governance` check exit 1。
- 本地等价验证：Python 仓 `scripts/check_policy_version_sync.py`、`scripts/analyze_policy_conflicts.py`、`scripts/eval_after_sale_policy.py`、`scripts/ci_policy_gate.py`、`scripts/policy_release.py` 均可执行；当前三处版本均为 `2026-12-21.2`，门禁 PASS；Java `application.yaml`/Service 默认版本未再漂移。

### 4. 测试与验证（2026-12-22）

- Java：`mvnw test` 全量 **49/49** 通过（含 `AfterSaleServiceIntegrationTest` 17、`PythonAgentStreamTest` 4、`AdminAuthIntegrationTest` 3、`AdminRbacTest` 3、`AdminMallServiceIntegrationTest` 5、`FeishuAlertNotifierTest` 2、`SeckillAdminPolicyTest` 3、`SeckillAdmissionExistingOrderTest` 2、`SeckillCompletionIntegrationTest` 5、`AuthInterceptorTest` 4、上下文 1）；本轮改动文件为 `PythonAgentStream.java`、`PythonAgentReply.java`、`PythonAgentStreamTest.java`。
- Python：全部 16 个 `scripts/test_*.py` 通过（新增 `test_observability.py`、`test_policy_governance.py`，含真实 Postgres `test_graph1_postgres.py`）；`ci_policy_gate.py --java-root C:\SalesWithAgent\SalesWIthAgent` PASS；`/metrics`/`/health/alerts`/`/health/policy-index` 在运行中的 Python 服务实测 200（带 `X-Request-Id` 回写一致）。
- 未做/注意：Prometheus/Alertmanager 进程未在本机启动，规则 YAML 仅做语法/键名校验；真实跨服务日志串联依赖 Java 进程重启后加载新的 Agent 转发类（本轮 Java 8080 在后段未监听，未做真实 Java→Python trace E2E，仅 Java 单测 + Python 实测入站/响应头与出站头）；生产灰度按 `ops/policy/README.md` 的实例级 `AFTER_SALE_POLICY_FILE` 流程执行，未做按用户/会话流量染色（产品拍板项）。

---

## 二十五、告警历史/确认/静默与业务经营看板（2026-12-22）

### 1. 本轮新增范围

- 告警历史：秒杀告警触发/恢复落库，管理端按状态、天数、关键字分页查询；
- 告警确认：管理员确认后停止该告警的飞书重复提醒，告警仍保持 OPEN 直到指标恢复；
- 告警静默：管理员选择 15 分钟~7 天静默期并填写原因，静默期内不发飞书提醒，到期后若告警仍未恢复则恢复提醒；
- 业务经营看板：GMV、退款、净收入、客单价、支付率、订单结构、每日趋势、商品 Top 5、售后分布、运营快照；
- 菜单：新增「经营看板」「告警历史」；后端新增 `ALERT_MANAGE` 权限点（超级管理员、运营可确认/静默，其他角色只读）。

### 2. 告警历史数据模型

新增幂等 SQL：[`docs/sql/seckill_alert_event.sql`](C:/SalesWithAgent/SalesWIthAgent/docs/sql/seckill_alert_event.sql)（本地 MySQL 已执行）。

表 `seckill_alert_event` 关键字段：

- `alert_key`：稳定告警键，如 `reconcile_open`、`activity_frozen`、`expired_pending_orders`、`outbox_backlog`、`counter_failed:<metric>`
- `alert_type` / `severity` / `message` / `metric_value` / `threshold_value`
- `status`：`OPEN` / `RESOLVED`
- `first_triggered_at`、`last_seen_at`、`resolved_at`、`occurrence_count`
- 确认：`acked`、`acked_by`、`acked_at`、`ack_note`
- 静默：`silenced_until`、`silenced_by`、`silenced_at`、`silence_reason`
- 通知：`notified`、`notified_at`（用于提醒间隔和恢复通知判断）
- `open_alert_key` 生成列 + 唯一索引 `uk_alert_open_key`：同一 `alert_key` 同时只允许一条 `OPEN`，多实例并发巡检由数据库兜底

告警状态机：

```text
条件出现 -> INSERT OPEN（first_triggered_at）
条件持续 -> 更新 message/metric/last_seen_at
条件消失 -> UPDATE status=RESOLVED, resolved_at（释放 open_alert_key）
新一次触发 -> 新建一条 OPEN，历史保留
```

### 3. 告警同步与飞书提醒语义

- `SeckillMonitorServiceImpl` 在原有 `alerts` 字符串列表之外新增 `alertItems`（稳定 key/类型/级别/数值/阈值），原 `alerts` 文案保持兼容；
- `SeckillAlertScheduler` 每次巡检（默认 30 秒）：
  1. 若任一监控指标为 `-1`（DB 读取失败），跳过本轮同步，避免把 OPEN 告警误判为已恢复；
  2. 调 `SeckillAlertService.sync(alertItems, reminderMinutes)`：新建/刷新/恢复告警；
  3. 对未确认、未静默且到提醒周期的告警发送飞书；首次触发立即发送，之后按 `app.alert.reminder-minutes`（默认 15 分钟）重复提醒；
  4. 对本次恢复且此前通知过的事件发送恢复摘要；飞书未配置时只落历史、不发送、不标记 notified。
- 确认/静默不改变告警 OPEN/RESOLVED 状态，只抑制提醒；静默到期后若条件仍存在，下一次到提醒周期会重新提醒。
- 新增配置 `app.alert.reminder-minutes`，环境变量 `ALERT_REMINDER_MINUTES`。

### 4. 告警历史/确认/静默接口

新增 `AdminAlertController`（`/api/admin/alerts`）：

```text
GET  /api/admin/alerts?status=ALL|OPEN|RESOLVED&days=30&keyword=&page=1&size=10
POST /api/admin/alerts/{id}/ack       body: { "note": "可选备注" }
POST /api/admin/alerts/{id}/silence   body: { "minutes": 60, "reason": "必填原因" }
```

- 查询权限：`DASHBOARD_VIEW`（四类角色均可查看）
- 确认/静默权限：`ALERT_MANAGE`（`SUPER_ADMIN`、`OPERATOR`）
- 只能对 `OPEN` 告警确认/静默；已恢复返回业务错误
- 静默时长 1~10080 分钟（7 天），原因必填且 ≤255 字
- 返回 `SeckillAlertVO` 含确认人/静默人用户名、静默是否当前生效、是否已被抑制提醒（`suppressed`）

新增前端 [`admin/components/alerts.js`](C:/SalesWithAgent/SalesWIthAgent/src/main/resources/static/admin/components/alerts.js)：

- 状态/天数/关键字筛选、分页、10 秒自动刷新
- 展示首次触发、级别、告警 key/内容、OPEN/RESOLVED、处置状态、最近发生/恢复时间
- 确认弹窗（可选备注）、静默弹窗（时长 + 必填原因）
- 无 `ALERT_MANAGE` 权限的只读角色只展示列表，不显示确认/静默按钮

### 5. 业务经营看板

#### 后端

新增：

- `AdminBusinessController`：`GET /api/admin/business/overview?days=7`（`DASHBOARD_VIEW`，四类角色可看）
- `AdminBusinessService` / `Impl`
- `AdminBusinessRepository`（只读聚合查询）
- `AdminBusinessOverviewVO`（含 `DailyMetric`、`OrderTypeMetric`、`TopProductMetric`、`AfterSaleMetric`）

统计口径（与 VO 注释、前端说明一致）：

- 订单/成交：按 `orders.created_at` 落在期间内统计；`paid_at` 非空视为已支付；
- GMV：期间创建且已支付订单的 `pay_amount` 合计，**未扣退款**；
- 退款金额：`after_sale_tickets.status='COMPLETED'` 且 `refunded_at` 落在期间内的 `refund_amount` 合计；
- 净收入：`GMV - 退款金额`；
- 客单价：`GMV / 支付订单数`；
- 支付率：期间创建订单中已支付订单数 / 期间创建订单数（百分比）；
- 每日趋势：按订单创建日统计下单/支付/GMV，退款按退款完成日单独统计；前端用 GMV 做条形趋势；
- 商品 Top 5：期间创建且已支付订单的 `order_items` 按销量降序，GMV 未扣退款；
- 售后状态分布：期间创建的售后单按状态统计；
- 运营快照（不随期间变化）：用户数、商品数、低库存商品数（`stock <= 10`）、上架优惠券、启用轮播、未结束/冻结活动、OPEN 差异、Outbox 待投递、待审核售后；
- 非法天数（<1 或 >365）返回业务错误；`outboxBacklog` 读取失败返回 -1，前端显示“未知”。

#### 前端

新增 [`admin/components/business.js`](C:/SalesWithAgent/SalesWIthAgent/src/main/resources/static/admin/components/business.js)：

- 期间切换：今天 / 近 7 天 / 近 30 天 / 近 90 天；
- 汇总卡片：GMV、退款、净收入、支付订单、客单价、支付率、下单总数、已取消/待支付；
- 订单结构表、每日趋势表（含 GMV 条形）、商品 Top 5、售后状态分布、运营快照卡片；
- 页面明确展示统计口径，避免“GMV 未扣退款/净收入已扣退款”理解偏差。

### 6. 权限矩阵补充

- `ALERT_MANAGE` 仅授予 `SUPER_ADMIN`、`OPERATOR`；`AFTER_SALE_REVIEWER`、`MONITOR_VIEWER` 只能查看告警历史；
- 「经营看板」「告警历史」对所有具备 `DASHBOARD_VIEW` 的角色可见；
- 后端仍为最终校验（`AdminAlertController` 的 ack/silence 使用 `ALERT_MANAGE`，`AdminBusinessController` 使用 `DASHBOARD_VIEW`）。

### 7. 验证结果

- 新增 `SeckillAlertServiceIntegrationTest` 1 个（真实 MySQL，事务回滚）：
  - 触发两个告警 -> 首次通知 -> 标记已通知后 15 分钟间隔内不重复通知 -> 提醒间隔为 0 时重新进入 notify；
  - 确认/静默后 `sync` 不再返回待通知事件；
  - 条件消失后置 RESOLVED、返回此前通知过的恢复列表；
  - 已恢复告警不能再确认/静默；非法静默时长/空原因/非法状态筛选被拒绝。
- 新增 `AdminBusinessServiceIntegrationTest` 2 个（真实 MySQL，只读）：
  - 7 天看板返回 7 个每日点、2 个订单类型、6 个售后状态，金额/支付率/快照字段非空，日期范围正确；
  - 天数 0/366 被拒绝。
- `AdminRbacTest` 补充 `ALERT_MANAGE`：运营允许、售后审核/只读监控拒绝。
- 全量 Java 测试：**52 个用例，0 failure / 0 error**：
  - `AdminAuthIntegrationTest` 3、`AdminMallServiceIntegrationTest` 5、`AdminRbacTest` 3、`AfterSaleServiceIntegrationTest` 17、`PythonAgentStreamTest` 4、`AuthInterceptorTest` 4、`FeishuAlertNotifierTest` 2、应用上下文 1、`SeckillAdminPolicyTest` 3、`SeckillAdmissionExistingOrderTest` 2、`SeckillCompletionIntegrationTest` 5、`SeckillAlertServiceIntegrationTest` 1、`AdminBusinessServiceIntegrationTest` 2；
- admin 前端全部 JS 通过 `node --check`；全部 admin Vue 模板（含新增 `business.js`、`alerts.js`）编译通过。
- `SeckillAlertScheduler` 增加 `app.seckill.alert-scheduler-enabled` 开关（默认 `true`）；测试资源 `src/test/resources/application.properties` 中设为 `false`，避免后台巡检在自动化测试期间写真实告警历史库。

### 8. 未做/后续

- 告警历史还没有自动归档/清理策略（当前永久保留，可按需按时间归档）；
- 告警确认/静默未接入钉钉/企业微信等其他渠道；飞书提醒规则已实现；
- 业务看板没有导出 Excel/CSV，也没有按活动/品类维度细分（当前订单类型 + 商品 Top 5 + 售后分布 + 运营快照）；
- 经营看板没有按小时粒度或自定义日期范围，当前固定为最近 N 天（1/7/30/90）；
- 真实浏览器点击验证、真实飞书 webhook、真实 Redis/Kafka 环境仍待联调；
- 告警历史/业务看板接口需要重启应用并确保已执行 `docs/sql/seckill_alert_event.sql`。

## 二十六、Agent 写操作 UI 交接（人工最终确认，2026-12-22）

### 1. 目标与边界

- 用户对 Agent 提出：**下单（仅结算当前购物车）**、取消订单、支付、确认收货、评价、申请售后、取消售后、填写退货物流、修改地址时，Agent 先用只读工具校验/追问，再在回复中给出“打开对应业务界面”的操作卡片。
- 前端点击卡片只做**导航/打开现有页面/弹窗并预置参数**；真正的取消订单、支付、确认收货、提交评价、提交售后申请、取消售后、提交退货物流、提交订单、保存地址等写操作，仍由用户在现有业务界面点击最终确认按钮触发；Agent 不新增写工具、不直接调用任何写接口。
- 不改现有业务写接口、Controller/Service 写逻辑；只扩展两个 Agent 接缝与消息读取展示。

### 2. Java 侧改动（消息持久化 operation card）

- `Agent/PythonAgentStream.java`：
  - Python SSE `done` 帧新增可选 `ui_action` 字段（成功轮次才有）；`PythonAgentStream` 在落库助手回复时解析 `data.ui_action`，以 `extra = {"ui_action": ...}` 一并落库到 `agent_messages.extra`；
  - 提取失败/无 action 时不影响正常回复落库；原 `done` 帧仍原样转发给前端；
  - `persistReply` 增加 extraJson 参数（fallback 落库固定 null）。
- `VO/MessageVO.java`：新增 `JsonNode extra`（`tools.jackson.databind.JsonNode`），历史消息接口 `/api/support/conversations/{id}/messages` 返回 `extra`，`persisted` SSE 事件的 `reply` 也带 `extra`。
- `Repository/SupportRepository.java`：
  - `MESSAGE_SQL` 增加 `extra` 列；行映射解析 JSON 为 `JsonNode`（旧脏数据/非 JSON 按无 extra 处理）；
  - `insertReply(conversationId, content, role, extraJson)` 四参重载；插入 SQL 使用 `CAST(:extra AS JSON)`；原三参 `insertReply/sendMessage` 保持兼容并传 null；
  - **复用已有的 `agent_messages.extra` JSON 扩展列，无需新增/修改 DDL**（本机 MySQL 已验证）。
- 测试：
  - `PythonAgentStreamTest` 5/5：原有 4 组 + 新增 `persistsUiActionExtraFromDoneFrame`（done 帧带 `ui_action` 时转发并落库 extra）；
  - `SupportRepositoryExtraIntegrationTest` 2/2（真实 MySQL，`@Transactional` 回滚）：四参 insert 写入/读回 `extra.ui_action`、三参旧接口仍写入 null；
  - Java 全量测试：**55 个用例，0 failure / 0 error**。

### 3. 静态前端改动（`src/main/resources/static`）

- `js/api.js`：`mapSupportMessage` 映射 `extra` 与 `uiAction = extra.ui_action`，历史消息/`persisted` 均可渲染操作卡片。
- `js/components/SupportView.js`：
  - 新增 `SUPPORT_UI_ACTION_META` 与 action 卡片模板（标题/说明/按钮）；`done`/`persisted`/历史消息均支持；
  - `openUiAction` 仅打开业务界面：
    - `cart_checkout`：`Cart.load()` 后以当前勾选购物车商品打开现有 `Checkout`；无选中商品提示并打开购物车；
    - `order_cancel/order_pay/order_receive/order_review`：跳转订单详情（评价可带预设商品）；
    - `after_sale_apply`：带 `afterSaleType/items` 跳转订单详情并自动打开售后申请弹窗；
    - `after_sale_cancel/after_sale_return`：跳转 `#/me/aftersales` 并定位目标售后单（退货物流自动打开填写弹窗）；
    - `address_edit`：跳转 `#/me/address`；带 `addressId` 时打开编辑表单，否则打开地址管理列表。
  - 不调用任何下单/取消/支付/售后/物流/评价/地址写 API。
- `js/store.js`：新增一次性 `Store.uiPreset`（登录清理时置 null）；目标页面消费后立即清空，不持久化业务数据。
- `js/components/OrderDetail.js`：新增“确认收货”按钮与已完成订单项“评价”链接（复用现有 `Orders.receive` / `Store.rv`/`ReviewForm`）；加载后消费 `after_sale_apply`/`order_review` 预置，`AfterSaleForm` 接收 preset。
- `js/components/AfterSaleForm.js`：支持 `preset`（售后类型、商品行/数量预选；仍由用户检查并点击提交）。
- `js/components/AfterSalePanel.js`：加载后消费 `after_sale_cancel/after_sale_return` 预置，定位/高亮售后单（`.as-card.focus`），退货物流自动打开原填写弹窗。
- `js/components/AddressPanel.js`：消费 `address_edit` 预置，必要时加载地址簿并打开编辑表单。
- `css/pages.css`：新增 `.support-action-card` 与 `.as-card.focus` 样式。
- 全部改动 JS 已通过 `node --check`。

### 4. 跨仓验证与部署注意

- Python 侧新增 `app/graph1/ui_actions.py`、`app/graph1/ui_action_answer_guard.py` 与 `scripts/test_ui_actions.py`；`Plan.ui_action`/`State.ui_action`/`verify_evidence` 门禁/回答硬校验/SSE `done.ui_action` 已实现；Python 全部 **17 个** `scripts/test_*.py` 通过。
- 实测 Python 服务（真实 LLM + Java 8080）对“取消订单 / 结算购物车 / 取消售后 / 修改地址 / 申请仅退款售后”均返回对应 `ui_action`（详见 Python 仓 `.docs/Agent-完成步骤清单.md` §3.13）。
- **重启要求**：8080 上当前运行的 Java 进程是本次改动前启动的旧字节码；需要重启 Java 应用后，新的 `extra` 持久化逻辑和更新后的静态 JS 才会生效（本次未杀该进程）。建议重启后执行一次：对话让 Agent 生成操作卡片 → 点击打开业务界面 → 用户点击最终确认 → 刷新会话确认历史消息仍显示操作卡片。
- 未做真实浏览器全量点击验证与所有 9 类操作的逐一真实 Java→Python E2E；当前由 Java 55 项测试、Python 17 项测试、Python SSE 真实 LLM 冒烟与前端 JS 语法检查覆盖。

---

## 二十七、Java 售后规则元数据化 + Java precheck 权威决策 + RAG 发布门禁（2026-12-22）

### 1. 目标

按用户确认的三项演进要求实现：

1. **Java 售后规则元数据化，让 Python 政策对齐**；
2. **Python 风险决策尽量依赖 Java precheck，减少 Python 侧自行判断资格**；
3. **政策版本与发布流水线绑定，Python RAG 重建后才允许发布**。

跨仓改动同时落在：

- Java：`C:\SalesWithAgent\SalesWIthAgent`
- Python：`C:\agent-service`

### 2. Java 规则元数据化

#### 2.1 规则元数据文件

新增 `src/main/resources/after-sale/after-sale-rules.json`，从 Python 现行政策 `after_sale_policy.yaml` 对齐生成（12 条规则 + defaults）：

- `schema_version / policy_id / policy_version / timezone / receive_window_hours`
- `defaults: decision / reason_code / message`
- 每条规则：`id / title / priority / enabled / when / decision / reason_code / message / error_code`
- 规则条件与 Python 政策完全同构（all/any/not/leaf fact+op+value），包括：
  - AS-002 换货不支持
  - AS-101/102 待发货/待收货退货退款不支持
  - SK-001/002 秒杀未支付/秒杀退货退款
  - AS-003 进行中售后
  - AS-201/202/203/204 可申请规则
  - AS-301/302 已完成超时/缺签收时间
- AS-003 的 Java 错误码为 `AFTER_SALE_DUPLICATED`，其余 ineligible 为 `AFTER_SALE_NOT_ALLOWED`。

#### 2.2 Java 规则引擎与接入

新增 `Service/AfterSaleRuleMetadataService`：

- 启动时加载 classpath 元数据；
- 启动时校验元数据 `policy_version` 与 `app.after-sale.policy-version` 一致，不一致直接 fail fast；
- 支持 all/any/not 与 eq/ne/in/not_in/lte/lt/gte/gt/is_null/is_not_null 三值逻辑；
- 按 priority 降序命中首个 TRUE 规则，缺事实返回 need_info，未命中走 defaults；
- 暴露 `evaluate(Map<String,Object> facts)`，事实键与 Python 一致（`order.status`、`order.order_type`、`order.receive_time`、`order.paid_at`、`order.after_sale_active`、`hours_since_receive`、`request.after_sale_type`）。

`Service/Impl/AfterSaleServiceImpl` 接入：

- `apply` 删除原手写订单级状态/类型/秒杀/进行中售后判断，改为调用元数据引擎；非 eligible 按规则 `error_code` 抛 `AFTER_SALE_DUPLICATED` 或 `AFTER_SALE_NOT_ALLOWED`，message 使用规则 message；
- `precheck` 改为同一元数据引擎给出订单级结论；商品行/数量/金额仍复用原 `evaluateItems/calculateItems`；
- `precheck` 返回新增：
  - `decision`（eligible/ineligible/need_info）
  - `reasonCode`（与 Python 政策 reason_code 对齐）
  - `matchedRuleId / matchedRuleTitle / message`
  - `orderRuleId`（订单级 eligible 但商品行校验失败时保留原订单规则 id，如 AS-201）
  - `decisionSource=JAVA_RULE_METADATA`
- 商品行失败时 Java 预检直接合并为 `decision=ineligible / reasonCode=AFTER_SALE_ITEM_INVALID / matchedRuleId=null / orderRuleId=<订单级规则>`，Python 不再自行决定商品行是否可退；
- `precheck` 支持 `afterSaleType=EXCHANGE`（由 AS-002 返回 ineligible，不再因 Java 枚举不支持直接抛错）；
- `InternalAfterSaleController` 新增 `GET /internal/aftersales/policy-metadata`，返回 Java 规则元数据，供 Python/CI 对齐读取。

#### 2.3 Java 测试

- 新增 `AfterSaleRuleMetadataServiceTest`（2 个）：版本/规则数量/启动版本不一致 fail-fast；订单级 10+ 决策矩阵（待发货、退货退款、秒杀、未支付、进行中售后、168h 边界、超时、缺签收时间、换货、默认状态）。
- `AfterSaleServiceIntegrationTest` 原有 precheck 测试补充 `decision/reasonCode/matchedRuleId/orderRuleId/decisionSource` 断言，并新增 `precheckExchangeReturnsJavaRuleMetadataDecision`；测试数 17 → 18。

### 3. Python 政策对齐与 Java precheck 权威化

#### 3.1 政策治理对齐检查

`agent-service/app/policy_governance.py` 新增：

- `read_java_policy_metadata`：读取 Java `after-sale-rules.json`；
- `check_rule_metadata_alignment`：逐条比较 Python 政策与 Java 元数据；
  - 比较 `policy_id / policy_version / timezone`；
  - 比较 defaults 的 `decision / reason_code / message`；
  - 比较每条规则的 `id / title / priority / enabled / when / decision / reason_code / message`；
  - 缺失/多余规则直接失败；
- `ci_policy_gate.py` 门禁从 3 步扩展为 4 步：版本同步 → 规则元数据对齐 → 冲突/遮蔽 → 回归 CLI；
- `check_version_sync.py` 仍只做版本同步；完整对齐在 `ci_policy_gate.py` / `run_ci_gate`；
- 测试 `scripts/test_policy_governance.py` 扩展：真实 Java 元数据对齐、伪造篡改 AS-201 规则必失败、`_write_fake_java` 同时写元数据。

#### 3.2 Python precheck 工具改为 Java 结论权威

`agent-service/app/tools.py` 的 `precheck_after_sale`：

- 所有售后类型（含 EXCHANGE）统一调用 Java `POST /internal/aftersales/precheck`；
- 校验 Java 返回 `policyVersion` 与本地 Python 政策版本一致，不一致 fail closed 返回 upstream_error；
- 当 Java 返回 `decision/reasonCode` 时：
  - `decision / reasonCode / matchedRuleId / orderRuleId / message` 全部以 Java 为准；
  - Python 仅按规则 id/reason_code 查本地政策，补充 `citation / guidance / matched_rule_title`；
  - 输出 `decision_source=java_precheck`；
- 仅当旧版 Java 响应缺少 `decision/reasonCode` 时回退 Python `evaluate_policy`，输出 `decision_source=python_policy_fallback` 并记 warning；
- 保留 Java `itemsValid=false` 时 eligible→ineligible 的防御覆盖（兼容旧 Java）；
- 测试 `scripts/test_after_sale_policy.py` 更新：
  - Java 结论与本地政策不一致时 Java 优先；
  - EXCHANGE 走 Java precheck 并命中 AS-002；
  - Java 缺结论字段时显式 fallback；
  - 版本不一致 fail closed；
  - 原 28 例政策回归、RAG、Graph 工具测试保持通过。

### 4. RAG 索引重建回执与发布流水线绑定

#### 4.1 索引完整性校验

`app/policy_rag.py` 新增 `verify_policy_index(policy, client=None)`：

- 检查 `policies` 集合存在、当前 `policy_version` 行集合完整；
- 按 `clause_documents(policy)` 期望的 rule_id（启用规则 + DEFAULT）核对实际 rule_id 集合、缺失/重复项与行数；
- 返回 `ok / expected_rows / actual_rows / missing_rule_ids / duplicate_rule_ids / reason`。

`app/create_policy_milvus.py`：

- 重建成功后通过 `write_index_receipt` 写 `data/policy_index_receipt.json`；
- 回执绑定 `policy_id / policy_version / policy_sha256 / rows / rule_ids / collection / built_at`；
- 重建失败不会更新回执；发布时回执与政策哈希不一致即拒绝。

#### 4.2 发布流水线门禁

`app/policy_governance.py` 新增：

- `release_policy(...)`：门禁 →（可选 `--build-index`）→ 校验 RAG 索引（回执 + 在线集合）→ 归档 → 写入发布 manifest；
- `verify_index_receipt`：回执与当前政策 SHA-256/版本/规则集合完全绑定；
- `verify_release_index`：回执 + `verify_policy_index` 在线校验双重通过才 ok；
- `write_release_manifest`：写 `data/policy_release_manifest.json`，包含政策版本、SHA-256、规则集合、门禁结果、索引回执/在线校验摘要、归档路径；
- 任一门禁/索引校验失败：不归档、不写 manifest、返回非 0；
- `scripts/policy_release.py` 改为调用 `release_policy`，新增 `--manifest`、`--eval-report`；保留 `--dry-run/--build-index/--no-archive`；`--dry-run` 不重建/不归档/不写 manifest。

#### 4.3 Python 测试

- `scripts/test_policy_governance.py` 新增：
  - Java 元数据规则对齐/篡改失败用例；
  - RAG 重建回执生成、校验、篡改 rows 失败；
  - 发布：索引校验失败时拒绝归档/不写 manifest；索引校验通过时归档并写 manifest（绑定 policy_version/hash/规则/门禁/索引）；
  - dry-run 保持只输出计划与灰度/回滚指引；
- `scripts/test_after_sale_policy.py` 新增：
  - Milvus Lite 重建后 `verify_policy_index` 通过，旧版本校验失败；
  - Java precheck 权威优先/fallback/版本不一致用例。

### 5. CI/文档

- Java `.github/workflows/policy-governance.yml` 触发路径新增 `src/main/resources/after-sale/after-sale-rules.json`；
- Python `.github/workflows/policy-governance.yml` 改为缺 `JAVA_REPO_REPOSITORY` 时 warning 跳过跨仓步骤（与 Java 仓策略一致），门禁步骤说明加入规则元数据对齐；
- Python `ops/policy/README.md` 更新：元数据事实源、Precheck 权威化、RAG 回执/manifest 发布流程与命令。

### 6. 验证结果（2026-12-22）

- Java：新增 `AfterSaleRuleMetadataServiceTest` 2、`AfterSaleServiceIntegrationTest` 新增 1（共 18）；全量 Java 测试 **58/58 通过**（含管理员/秒杀/告警/经营看板/Agent UI 等既有测试）。
- Python（venv）：
  - `scripts/test_policy_governance.py`：全部通过（版本同步 + 元数据对齐 + 冲突 + 回归 + 归档/发布回执/manifest 测试）；
  - `scripts/test_after_sale_policy.py`：全部通过（规则矩阵/回归/RAG 建库+verify/工具权威决策/Graph 流程）；
- 说明：Python 测试需使用 `C:\agent-service\.venv\Scripts\python.exe`，Windows 控制台下 CLI 帮助中文比较需设置 `PYTHONUTF8=1` / `PYTHONIOENCODING=utf-8`。

### 7. 未做/注意

- Python 侧本地政策规则仍保留用于回归/RAG/旧版兼容；新版本路径下最终资格由 Java precheck 决定；
- 真实发布（`--build-index`）需停止占用 `data/milvus.db` 的服务并配置 embedding API；本轮未执行真实发布，仅用本地测试验证回执/拦截/manifest 生成逻辑；
- 未执行真实 Java→Python→RAG 的端到端联调（需要同时运行 Java、Python、Milvus/embedding 环境）；
- Python 仓 `.github/workflows/policy-governance.yml` 仍为跨仓 checkout 模式，需要在 Python 仓配置 `JAVA_REPO_REPOSITORY` 后才会运行完整门禁。

## 二十八、UI 卡片注册表（Python 唯一事实来源）+ 全量前端写入口登记（2026-12-22）

### 1. 目标与边界

- 用户要求把“能调哪些卡片”注册在一处，由 Agent 按用户问题决定是否调用，并把领取优惠券等全部 UI 写入口一起登记，避免每加一个动作都逐一改 Agent 流程。
- 注册表放 Python（`app/graph1/ui_action_registry.py`），Java **本轮无后端/数据库改动**；上一节已实现的 `agent_messages.extra` JSON 持久化是通用的，`ui_action` 新增的 `card` 元数据会随 `JsonNode` 自动透传/持久化/回传历史，无需改表/改字段。
- 仍然遵守：Agent 不调用任何写接口，卡片 handler 只打开现有页面/弹窗并预置展示参数；最终确认按钮由用户在业务界面点击；读取失败/无证据时由确定性门禁拦下。

### 2. 注册表登记结果（24 张卡片，23 启用 + 1 关闭）

- 订单：`cart_checkout`（仅结算当前购物车）、`buy_now`（**关闭**：用户明确约定 Agent 下单仅允许打开当前购物车结算，不开放立即购买；登记保留用于盘点/后续按产品决定开启）、`order_cancel/order_pay/order_receive/order_review/order_reorder`；
- 售后：`after_sale_apply/after_sale_cancel/after_sale_return`；
- 地址：`address_create/address_edit/address_delete/address_set_default`；
- 优惠券/收藏：`coupon_claim`、`favorite_add/favorite_remove/favorite_shop_remove`；
- 购物车/评价/秒杀/帮助：`cart_add`、`cart_manage`（覆盖数量/勾选/全选/删除单项/删除选中）、`review_useful`、`seckill_join`、`help_report/help_feedback`。
- 注册表每项声明卡片文案、参数白名单/校验、只读 evidence、先调用工具、gate、frontend handler、启停、`covers`（覆盖的写入口）与 `forbidden_claims`（回答硬校验词）；planner 目录由注册表动态生成，不再手写 action 清单。
- 全部前端写入口覆盖（test 强制校验）：createOrder/cancelOrder/payOrder/receiveOrder/createReview/reorder/applyAfterSale/cancelAfterSale/submitAfterSaleReturn/createAddress/updateAddress/deleteAddress/setDefaultAddress/claimCoupon/toggleFavorite/toggleFavoriteShop/addCartItem/updateCartItem/selectAllCart/removeCartItem/removeSelectedCart/markReviewUseful/submitSeckill/submitReport/submitFeedback/Detail.buy。
- 范围外（未登记为顾客业务卡片）：登录/注册/退出等账号会话写操作、客服对话消息/已读（对话自身）、后台管理接口（非顾客端 UI）。`buy_now` 在上表明确关闭而非暴露给 Agent。

### 3. 前端静态改动（`src/main/resources/static`，未改 Java 写接口）

- `js/components/SupportView.js`：删除前端第二份 `SUPPORT_UI_ACTION_META`，卡片标题/说明/按钮统一读取后端 `action.card`；新增 `SUPPORT_UI_ACTION_HANDLERS` 注册全部 24 个 action 的界面适配器（handler 仅打开页面/弹窗/预置，不调用写 API）。
- 新增卡片落点与预置（`Store.uiPreset` 一次性消费后清空）：
  - `coupon_claim` → `CouponPanel` 切领券中心并高亮目标券；
  - `cart_add` → `Detail` 预选规格/数量并定位购买区；`cart_manage` → `CartDrawer` 定位目标商品；
  - `favorite_add` → `Detail` 定位收藏按钮；`favorite_remove` → `FavoritesView` 商品列表定位；`favorite_shop_remove` → 收藏的店铺；
  - `review_useful` → `Detail` 切评价区并定位目标评价；
  - `address_create/address_delete/address_set_default` → `AddressPanel` 新增表单/高亮目标地址；
  - `order_reorder` → `OrderDetail` 新增“再次购买”按钮（复用原 `Orders.reorder`）；
  - `seckill_join` → `#/seckill`（用户选商品/地址并点击立即抢购）；
  - `help_report/help_feedback` → 原 HelpCenter 举报/反馈弹窗。
- 涉及静态文件：`SupportView.js`、`api.js`、`store.js`、`OrderDetail.js`、`Detail.js`、`FavoritesView.js`、`CartDrawer.js`、`AddressPanel.js`、`CouponPanel.js`、`AfterSaleForm.js`、`AfterSalePanel.js`、`css/pages.css`（上一轮已加操作卡片/售后高亮样式）。
- `buy_now` handler 仍保留（打开商品详情由用户点击立即购买），但默认不进入 planner 目录；如需开放须先按用户约定变更注册表启停并确认。

### 4. 验证与部署注意

- Python：新增 `scripts/test_ui_action_registry.py`；全部 **18 个** `scripts/test_*.py`（含真实 Postgres checkpointer 测试，本轮已重新启动本地 checkpoint Postgres `127.0.0.1:55432`）通过；`test_ui_actions.py` 更新至 parser_v5/planner_v7/responder_v9。
- 前端改动 JS 9 个文件 `node --check` 通过；前端 handler 契约由 `test_ui_action_registry.py` 读取本仓 `SupportView.js` 校验（24 个 action 全部有 handler，前端不再维护第二份 action 文案）。
- Python 服务真实 LLM SSE 冒烟：
  - “我抢购的时候遇到问题，帮我打开限时秒杀页面看看” → `seckill_join`；
  - “我要提交一个意见反馈” → `help_feedback`；
  - “我想取消收藏之前收藏的一个店铺” → `favorite_shop_remove`（parser 原先会追问“哪家店铺”，已在 parser 节点对列表/管理页类写操作做确定性放行，并在 parser_v5 prompt 增补规则）。
- Java：本轮无后端代码/测试改动；Java 侧此前全量测试（58/58，见上一节）与 `extra.ui_action` 持久化保持兼容。**运行 Java 应用时需重启以加载本仓最新静态 JS**（当前服务未由本轮启动；Python 8000 用于冒烟后保持运行，本地 checkpoint Postgres 55432 已启动）。
- 未做的范围：未在真实浏览器中逐一点击 24 张卡片；新增 action 的 handler/门禁逻辑由 Python 单测、前端契约测试、JS 语法检查覆盖。后续新增业务写入口时，按注册表条目补 `covers`、gate 与前端 handler 即可，无需再改 Agent graph/SSE/Java 持久化。

---

## 二十九、分级 Agent 写桥接 + 聊天内审批卡片持久化（2026-12-22）

> 用户授权修改 Java 后端，采用「Tier A 低风险直写 + Tier B 聊天内二次确认后写 + Tier C/表单型仍走业务界面」混合方案，并按用户选择实现聊天内带“确认执行/取消”按钮的确认卡片（不是纯文本确认）。Python 侧 §3.15 为同轮实现，见 Python 仓文档。

### 1. 写桥接接口与安全边界

- 新增 `Agent/AgentController/InternalAgentWriteController.java`：`POST /internal/agent/writes/{action}`，受 `PythonAgentInterceptor` 的 `X-Internal-Token + X-User-Id` 内部鉴权保护，必须带 `Idempotency-Key` 头；用户身份来自 `UserContext.requireUserId()`，不接受请求体中的 userId。
- 新增 `Agent/AgentService/InternalWriteService.java`：只接受注册白名单 16 个 action：
  - Tier A 直写：`favorite_add/favorite_remove`、`coupon_claim`、`cart_add`、`cart_update_quantity`、`cart_set_selected`、`cart_select_all`、`review_useful`；
  - Tier B 确认后写：`order_cancel`、`order_reorder`、`after_sale_cancel`、`after_sale_return`、`address_delete`、`address_set_default`、`cart_remove`、`cart_delete_selected`。
- 高风险 Tier C（`cart_checkout`/下单、`order_pay`、`order_receive`、`seckill_join`、`buy_now`）不提供写接口；表单型（`after_sale_apply`、`order_review`、`address_create/edit`、`help_report/feedback`）继续走业务界面。
- 复用既有 Service/Repository 的业务校验：售后状态机（取消/提交退货物流）、订单取消/再次购买状态（仅已完成/已取消可再次购买）、优惠券领取（已领取时幂等返回已有券）、地址归属、购物车归属、商品存在/规格/库存（加购和改数量校验库存、数量上限 99）。写入结果只返回必要字段，不返回完整手机号等敏感信息。

### 2. 幂等与审计

- 新增 `docs/sql/agent_write_request.sql` 与表 `agent_write_requests`（本地 MySQL 已执行建表）；新增 `Repository/AgentWriteRepository.java`。
- `InternalWriteService.execute` 为 `@Transactional`：业务动作与幂等记录同一事务；先用 `INSERT ... IN_PROGRESS` 抢占（`user_id + idempotency_key` 唯一键），冲突后 `SELECT ... FOR UPDATE`：
  - 同键同 action + 同参数 SHA-256：已有 `SUCCEEDED` 记录则直接返回缓存的结果 JSON，不重复执行业务；
  - 同键异 action/参数：返回业务错误“幂等键已被其他操作使用”；
  - 业务动作抛异常：整个事务回滚，幂等记录也不落库，允许用户稍后重试；
  - 请求参数归一化（Map key 排序）后计算 SHA-256，防止同键不同参被误重放。
- 写接口调用打点沿用 Python 侧内部请求指标/traceId，Java MDC 可关联同一 traceId。

### 3. 既有 Service/Repository 最小改动

- `FavoriteService/Impl` + `FavouriteRepository.setFavorite`：按 desired state 幂等设置收藏/取消收藏，校验商品存在；不再依赖 toggle 反向状态（避免超时重试把新增收藏变成取消）。
- `ReviewsService/Impl` + `ReviewsRepository.setUseful`：幂等设置“有用”状态（不会重复 toggle 取消）。
- `AddressRepository.deleteAddressByIdAndUserId`：删除地址带用户归属条件；`InternalWriteService` 先按 `getAddressByIdAndUserId` 校验归属再删除/设默认。
- `CartRepository.findItemByIdAndUserId`：购物车行按用户归属读取；`InternalWriteService` 更新数量/勾选/删除前校验归属与当前值。
- 修复 `CartRepository.reorderOrders` 单商品订单 `log.info(String.valueOf(e.get(1)))` 越界 bug，并改为空列表直接返回（订单再次购买写桥接会走到该方法）。

### 4. 审批卡片持久化

- `agent_messages.extra` JSON 扩展新增 `approval`（仅 `status=pending` 的 `action_write` 审批卡片随助手消息落库），`PythonAgentStream.extraOf` 同时保留 `ui_action`/`approval`；
- `PythonAgentStream` 在 done 帧发现 `approval_resolution` 时调用新增 `SupportRepository.resolveApprovalExtra(conversationId, approvalId, status)`：按会话 + `extra.approval.id` 查原消息，原地更新 `status=approved/rejected` 并写 `resolvedAt`，历史刷新后确认卡片显示终态、不再可点击；
- `MessageVO.extra`/前端 `api.js::mapSupportMessage` 透出 `extra.approval`；前端 `SupportView.js` 渲染确认卡片，点击“确认执行/取消”发送对应消息恢复 Python graph，收到 `approval`/`approval_resolved`/`done` 更新卡片；写成功按 action 刷新 Store。
- 审批卡片和消息 extra 的字段兼容旧数据：无 extra/旧三参 `insertReply` 继续正常。

### 5. 验证

- 新增 `InternalWriteServiceIntegrationTest`（6 例，真实 MySQL `@Transactional` 回滚）：favorite 幂等缓存重放/幂等键冲突不改变业务状态、desired-state 收藏、购物车加购/改数量/勾选/全选/删除选中、跨用户购物车/地址归属拒绝、地址默认/删除与重放、未知动作/缺幂等键。
- `PythonAgentStreamTest` 新增 2 例：pending approval 落库 extra；`approval_resolution` 调 `resolveApprovalExtra` 且终态不把 resolution 当新 approval 落库（共 7 组）。
- `SupportRepositoryExtraIntegrationTest` 新增 1 例：真实 MySQL 中 `extra.approval` 原地更新为 approved 并读回（共 3 组）。
- Java 全量测试 **67/67** 通过（16 个测试类）；`mvnw compile` 通过；前端 `SupportView.js`/`api.js`/`store.js` `node --check` 通过。
- 真实联调：Java 8080 已用本轮最新代码启动；Python `execute_write_action` 调真实 `/internal/agent/writes/favorite_add|favorite_remove` 均 HTTP 200 且返回 ok=true，测试数据已清理。
- 部署注意：其他环境需执行 `docs/sql/agent_write_request.sql`；本轮未在真实浏览器逐一点击审批卡片，真实 LLM 全链路审批恢复未跑；后续补 E2E 浏览器/真实 LLM 验收。
- 未闭环：Java 无店铺收藏领域表/接口，前端既存 `getFavoriteShops/toggleFavoriteShop` 无后端支撑；用户此前同意的“收藏店铺只读接口”无法在不新增店铺领域的情况下实现，故 `favorite_shop_remove` 暂不开放 Agent 写（仍由前端 UI 交接）；需另立需求补齐店铺表/收藏关系/查询接口。


---

## 三十、操作卡片完成后只移除卡片、保留 Agent 回复消息（方案 C，覆盖全部卡片）（2026-12-22）

> 用户在操作完成后选择方案 C：卡片直接从对话中移除（范围覆盖全部 UI 交接卡片 + 聊天内审批卡片），并明确要求**只移除卡片，不得移除 Agent 回复消息**。本轮仅跑 Maven 测试、未启动/停止 Java 服务；当前 8080 为 IntelliJ 运行配置启动的进程（非本轮启动）。

### 1. 后端实现

- `Repository/SupportRepository.java`：
  - 新增 `retireOperationCard(int conversationId, long messageId)`：使用 `UserContext.requireUserId()` 校验会话归属，只允许处理当前用户会话中 `role=assistant` 且 `extra` 含 `ui_action` 或 `approval` 的消息；**只从 `extra` 中移除 `ui_action/approval` 卡片字段，绝不删除消息行**，Agent 回复正文、`agent_conversations.last_message` 与会话预览保持不变；`extra` 移除后为空则置 NULL；跨用户/跨会话拒绝。
  - 新增 `removeApprovalCardMessage(int conversationId, long userId, String approvalId)`：审批确认/取消后按 `extra.approval.id` 找到原审批提示消息，仅移除该消息的 `approval` 卡片字段，保留 Agent 回复正文；重复移除幂等返回 false。
  - 移除旧的 `resolveApprovalExtra` 原地更新逻辑；历史遗留的已完成审批消息由前端读取时只清空卡片展示，保留消息正文。
- `Service/SupportService.java`、`Service/Impl/SupportServiceImpl.java`：新增 `retireOperationCard` 委托。
- `Controller/SupportController.java`：新增 `DELETE /api/support/conversations/{conversationId}/messages/{messageId}/card`，返回 `Result<Boolean>`。
- `Agent/PythonAgentStream.java`：`resolveApprovalIfPresent` 改为 `removeApprovalCardIfPresent(conversationId, userId, data)`，在 done 带 `approval_resolution` 时调用 `removeApprovalCardMessage`；前端也会在 `approval_resolved` 事件本地移除并调用接口，两侧幂等。

### 2. 前端实现（`src/main/resources/static/js`）

- `api.js::request`：非 GET 请求成功后广播 `sg:api-write-success`（method + path）；新增 `API.retireSupportCard(conversationId, messageId)`；`getSupportMessages` 对历史 `approval.status` 非 pending 的已完成审批消息只清空 `approval` 卡片展示，保留 Agent 回复正文。
- `store.js`：
  - 新增 25 条 `OPERATION_PATH_RULES` 与 `OPERATION_CARD_ACTIONS`，覆盖全部顾客端写入口：create_order、pay/receive/review、reorder、apply/cancel/return after-sale、address create/update/delete/set-default、coupon、favorite product/shop、cart add/update/select-all/remove/remove-selected、review useful、seckill、report、feedback。
  - `Store.operationCards` 保存已点击、等待对应业务完成的卡片上下文（支持多个、最多 10 个、2 小时过期）；写成功事件按最近匹配消费上下文、调用 `retireSupportCard` 并广播 `sg:operation-card-removed`。
- `components/SupportView.js`：
  - UI 交接 handler 成功返回后记录 `{conversationId, messageId, action, actionId, openedAt}`；缺少参数/无选中商品等失败分支返回 false，不记录无效上下文。
  - 监听 `sg:operation-card-removed` 时把对应消息的 `uiAction/approval` 置空、保留消息正文；审批卡片在 `approval_resolved` / `done.approval_resolution` 时清空本地 `approval` 卡片并调用后端接口。
  - 模板按钮改为 `openUiAction(message.uiAction, message)`，确保能绑定具体卡片消息。

### 3. 验证

- Java 全量测试 **68/68** 通过（16 个测试类）：
  - `SupportRepositoryExtraIntegrationTest` 新增/调整：移除审批/UI 卡片字段但保留 Agent 回复正文与会话预览、UI 卡片仅当前用户可移除、重复移除幂等；
  - `PythonAgentStreamTest`：done 帧 `approval_resolution` 触发移除原审批卡片字段（共 7 组）。
- 前端 `api.js`、`store.js`、`SupportView.js` 通过 `node --check`。
- Python 侧 `scripts/test_ui_action_registry.py` 前端契约新增断言：全部 UI 交接 action 均在 `store.js` 移除映射中，写成功广播/retireSupportCard/operationCards/本地移除链路完整；19 个 Python `test_*.py` 全绿（Python 代码本轮未改）。
- 未执行真实浏览器逐一点击验证；建议刷新前端后按 `订单支付→完成支付`、`地址新增/编辑`、`售后申请`、`审批确认/取消` 顺序验收：操作成功后对应卡片从对话中消失，但 Agent 回复正文、用户消息与会话预览保留；刷新历史仍无卡片、消息仍在。

---

## 三十一、举报中心 / 意见反馈数据落库（2026-12-23）

### 1. 背景与接入位置

- 前端 `HelpCenter.js` 已有「举报中心 / 意见反馈」弹窗，`api.js` 早已调用：
  - `POST /api/reports`，body `{ type, target?, content }`；
  - `POST /api/feedback`，body `{ type, content, contact? }`。
- 但此前后端没有对应的 Controller / Service / Repository，提交必然 404；本地数据库已有 `feedbacks` 表且为空，没有 `reports` 表。
- 新接口在 `JwtAuthenticationInterceptor` 的 `/api/**` 范围内、不在白名单中，因此必须用户登录；`userId` 通过 `UserContext.requireUserId()` 获取，不接受请求体中的 `userId`，避免伪造归属。
- 前端无需改动：现有 `API.submitReport / submitFeedback` 与后端路径、请求体一致；成功响应 `Result.ok(VO)` 会被 `request()` 解包，并继续触发 `sg:api-write-success`，供 `store.js` 将 `submit_report / submit_feedback` 对应 Agent 操作卡片收尾。

### 2. 数据库落库

- 新增 `docs/sql/report_feedback.sql`（幂等，可重复执行）：
  - 新增 `reports` 表：`id / user_id / type / target / content / status / created_at / updated_at`，`status=0` 待处理，索引 `(status, created_at)`、`(user_id, created_at)`；
  - `feedbacks` 使用 `CREATE TABLE IF NOT EXISTS` 保留已有结构（`id / user_id / type / content / contact / status / created_at / updated_at`），确保全新环境也可初始化；本地已有表不重复创建；
  - 本地 MySQL 已执行 `docs/sql/report_feedback.sql`，当前 `reports=0`、`feedbacks=0`（测试事务回滚不留数据）。
- 本轮只做提交落库，`status` 默认 `0`（待处理）；管理端查询/处理流转不在本轮范围内。

### 3. Java 实现

- DTO：`DTO/ReportDTO`（`type / target / content`）、`DTO/FeedbackDTO`（`type / content / contact`）。
- VO：`VO/ReportVO`、`VO/FeedbackVO`（`id / type / ... / status / createdAt`）。
- Repository：
  - `Repository/ReportRepository`：`JdbcTemplate + GeneratedKeyHolder` 插入 `reports`（显式 `status=0`），按主键回读 VO；
  - `Repository/FeedbackRepository`：同样方式插入 `feedbacks` 并按主键回读。
- Service：
  - `Service/ReportService` + `Impl/ReportServiceImpl`、`Service/FeedbackService` + `Impl/FeedbackServiceImpl`；
  - 提交方法 `@Transactional`；`userId <= 0` 抛出“未登录”；
  - 服务端最终校验（不依赖前端）：必填校验、trim、类型白名单（举报：商品问题/虚假宣传/违规内容/其他；反馈：功能建议/使用问题/界面体验/其他）、长度限制（type 20、content 500、target 128、contact 100）；
  - 选填字段 `target/contact` 空白归一化为 `NULL`；
  - 日志只记录 `userId / id / type`，不记录举报内容、涉及目标、联系方式，避免敏感信息扩散。
- Controller：
  - `Controller/ReportController`：`POST /api/reports`；
  - `Controller/FeedbackController`：`POST /api/feedback`；
  - 均从 `UserContext.requireUserId()` 取当前用户，`Result.ok(VO)` 返回落库后记录。

### 4. 测试

- 新增 `HelpCenterPersistenceIntegrationTest`（4 例，真实 MySQL + `@Transactional` 回滚）：
  - `reports` 插入后回读字段、`user_id` 归属、`status=0`、trim、选填 `target` 空白落 `NULL`；
  - 举报非法输入：空内容、类型不在白名单、内容/目标超长；
  - `feedbacks` 插入后回读字段、`contact` trim、选填空白落 `NULL`、非法类型拒绝；
  - 反馈非法输入：空内容、内容/联系方式超长、`userId=0` 未登录拒绝。
- Java 全量测试 **72/72 通过**（17 个测试类，0 failure / 0 error；含既有 Agent 写桥接、操作卡片移除、售后元数据等测试）。

### 5. 部署 / 验收注意

- 其他环境需先执行 `docs/sql/report_feedback.sql`；未建 `reports` 表时提交会失败。
- 未登录用户提交会被 JWT 拦截器返回 401，需要登录后提交（与既有 `feedbacks.user_id NOT NULL` 结构一致）。
- 本轮未在真实浏览器点击弹窗、未通过运行中的 8080 做 HTTP 验收；测试覆盖 Service → Repository → MySQL 落库链路（Controller 路由通过应用上下文加载校验）；8080 当前进程需重启后才能加载新接口。

---

## 三十一、用户画像持久化（Java/MySQL 主数据 + 行为推断 Outbox/Kafka，方案 B）（2026-12-23）

> 用户拍板：画像主数据放 Java/MySQL，Python 只走内部接口；显式偏好 + 当前会话约束 + 行为推断同时做；直接引入 Outbox + Kafka；治理采用方案 B——按现有服务协议默认可生成长期画像，暂不强制单独同意，但提供查看/清除接口。本范围内覆盖此前“不改 Java 后端”的约定。

### 1. 数据库（本机已执行）

- `docs/sql/user_profile.sql`（最新全量结构）：
  - `user_profile`：用户画像版本与时间，version 每次有效变更 +1；
  - `user_profile_entry`：`entry_type=explicit|inferred`、attribute/attribute_label/value/confidence/evidence_count/source/expires_at；显式偏好与推断标签分开；
  - `user_profile_attribute`：开放属性注册表（`attribute_key/attribute_label/value_type/cardinality/sensitivity/source`；唯一键 label 自动合并同义中文标签；无 pending/人工审核）；
  - `user_profile_evidence`：显式偏好证据，唯一键 `(user_id, source_type, source_id, attribute, value)` 保证同来源重试幂等；
  - `user_behavior_daily`：按 `user_id + stat_date + metric + dimension` 增量统计行为，供 90 天窗口推断标签使用。
- `docs/sql/user_profile_open_attributes.sql`（本机已执行）：为既有库迁移 `attribute_label`、创建 `user_profile_attribute` 并写入 seed 属性、回填旧条目标签。
- `docs/sql/user_memory.sql`：`user_memory`（memory_type/content/content_hash/source_id/source_conversation_id/source_turn_id/status；唯一键 `(user_id, source_id)` 幂等），MySQL 为语义记忆权威元数据；Milvus `user_memories` 只是向量索引。

### 2. Java 服务与接口

- 新增 `UserProfileRepository`、`Service/UserProfileService` + `Impl/UserProfileServiceImpl`、`VO/UserProfileVO` + `UserProfileEntryVO`、`DTO/UserProfilePreferenceRequest`。
- 新增 `Agent/AgentController/InternalProfileController`（内部鉴权）：`GET /internal/profile` 读取快照、`POST /internal/profile/preferences` 写入显式偏好候选、`POST /internal/profile/clear` 清除、`POST /internal/profile/memories` 保存语义记忆元数据、`POST /internal/profile/memories/resolve` 回表校验 Milvus 召回 id。
- 新增 `Controller/ProfileController`（JWT 用户鉴权）：`GET /api/profile` 查看画像、`DELETE /api/profile` 清除画像（清除画像主数据、证据、行为日统计、`user_memory` 元数据，并 best-effort 通知 Python 删除 Milvus 向量；不删订单/评价等源数据；前端按用户确认不做画像页面/入口）。
- 新增 `UserMemoryService/Impl`、`UserMemoryRepository`、`VO/UserMemoryVO`、`DTO/UserMemorySaveRequest/UserMemoryResolveRequest`：memory_type 白名单、内容长度、敏感信息（手机号/邮箱/证件号）拒绝、`(user_id, source_id)` 幂等保存、仅返回当前用户 ACTIVE 记忆。
- 新增 `Agent/AgentService/SemanticMemoryClient`：Java 清除画像时调用 Python `POST /internal/profile/memory/clear`（X-Internal-Token + X-User-Id）删除 Milvus 用户向量，失败只告警，检索时由 resolve 回表过滤兜底。
- 开放属性与合并规则（用户确认，替代固定属性白名单）：不再限制属性枚举；Agent 动态给出 `attribute/attributeLabel/cardinality`，Java 自动登记 `user_profile_attribute` 并直接生效，无 pending/人工审核；属性 key 规范化正则 `^[a-z][a-z0-9_]{0,63}$`，中文 label 最长 100；同中文 label 自动归并 canonical key；由 cardinality/注册表决定单值覆盖或多值累积；空证据/置信度越界/结构非法/敏感属性整体拒绝；同来源证据已存在时幂等跳过。
- 敏感信息服务端兜底：属性 key 黑名单（password/token/secret/otp/phone/mobile/email/id_card/bank 等）、中文 label 黑名单（密码/验证码/银行卡/身份证/手机号/邮箱/详细住址等）、值正则（手机号/邮箱/证件号）拒绝写入；这替代原“属性 allowlist 防自由画像”的做法，普通开放属性自动生效。
- 每用户画像容量（用户确认 60 条）：`@Value("${app.profile.max-entries:60}")`，`application.yaml` 新增 `app.profile.max-entries`（`PROFILE_MAX_ENTRIES`）；显式+推断合计超过上限时，先清理过期推断标签，再按贡献度升序淘汰上限的 1/3（60→20 条，批量淘汰后约剩 40 条，不每次写入抖动）；贡献度=显式 100 + confidence×30 + min(evidence_count,20)×3 + 最近证据 ≤30 天 +20 / ≤90 天 +10，同分淘汰最旧；name 等无永久保护；写入与行为推断重建标签后都会执行容量治理；新增 Micrometer `profile.entries.evicted`。
- 方案 B 实现：不校验单独同意标记，默认允许写入；用户可查看/清除；开放属性 + 敏感黑名单/长度/证据校验，敏感字段禁止直接入库。

### 3. 行为推断与 Outbox/Kafka

- 新增 `Outbox/ProfileEventPublisher`：在业务 `@Transactional` 事务内追加事件（`@Transactional(propagation=MANDATORY)`，事件写失败业务回滚）。完整事件类型：
  - `user.favorite.added/removed`（FavoriteServiceImpl）；
  - `user.cart.item_added/removed/updated`（CartServiceImpl；改数量记录 deltaQuantity，deleteSelected 逐项记录删除）；
  - `user.review.created`（ReviewsServiceImpl）；
  - `user.after_sale.applied/canceled/return_submitted`（AfterSaleServiceImpl）；
  - `user.coupon.claimed`（CouponsServiceImpl）；
  - `user.address.created/updated/deleted/set_default`（AddressServiceImpl + Agent 直删地址写桥接）；
  - 订单 `order.created/order.paid` 复用既有 Outbox 事件。
- 新增 `Outbox/ProfileBehaviorConsumer`（`profile-behavior-v1`）：`consume_log` 幂等 + 事务内累计 `user_behavior_daily`（metrics：order/favorite/cart_add/review/after_sale/coupon_claim/address_change），按近 90 天加权（order×3、favorite×2、cart_add×1、review×2；score>=3）计算 `category_interest` 推断标签（Top5、置信度 0.50+0.05×score 上限 0.95、90 天过期），更新 `user_profile.version`；售后/领券/地址暂只统计，可供后续标签扩展。
- Kafka 路由：
  - `KafkaOutboxPublisher` 按 `aggregate_type=USER` 路由到独立 topic `user-behavior-events`，订单仍走 `order-events`；
  - `KafkaOutboxConfig` 新增画像 topic/DLT topic 与独立监听容器工厂（独立 DLT `user-behavior-events.DLT`）；
  - 新增 `Outbox/KafkaProfileEventListener`（独立消费组 `profile-consumers`，仅在 `app.outbox.mode=kafka` 生效）；
  - `application.yaml` 新增 `app.kafka.profile-topic/profile-dlt-topic/profile-consumer-group`（支持环境变量覆盖）。
- 模式说明：`app.outbox.mode` 默认仍为 `in-process`；要实际走 Kafka 需设置 `OUTBOX_MODE=kafka` 并确保 broker/topic 可用；`in-process` 模式下 `OutboxMessageDispatcher` 直接调用同一画像消费者（本地测试路径）。

### 4. 验证

- Java 全量测试 **81/81** 通过（19 个测试类）：
  - `UserProfileIntegrationTest` 8 例：显式偏好幂等/校验/单值覆盖/清除、姓名/爱好/动态属性自动注册与同 label 归并、开放属性无 pending 与敏感属性拒绝、60 条上限超限按贡献度淘汰 20 条、行为消费幂等与推断标签、语义记忆元数据幂等/敏感信息校验/清除、售后/领券/地址/购物车改数量事件统计、清除画像不影响源数据；
  - 新增 `Outbox/KafkaOutboxPublisherTest`：USER 聚合路由到 `user-behavior-events`，ORDER 仍路由 `order-events`；
  - 既有测试全部回归通过。
- Python 侧 **21/21** `scripts/test_*.py` 通过（新增 `test_profile_memory.py`、`test_semantic_memory.py`；后者用临时 Milvus Lite 实测 `user_memories` 集合创建/upsert/用户过滤/删除，并验证摘要/回表/写入/敏感信息拦截）；parser 升 `parser_v8`（开放属性/中文 label/cardinality、敏感黑名单、姓名/宠物确定性兜底；画像直接渲染 Java 返回的 attributeLabel）。
- 未执行：真实 Kafka broker / `OUTBOX_MODE=kafka` 端到端、真实 LLM 提取显式偏好/语义摘要、Java→Python 清理内网联调；当前 8080 为 IntelliJ 运行配置启动的进程，需要重启加载本轮 Java 字节码。
- **前端范围（用户确认）**：画像定位为 Agent 根据聊天与业务行为在后台维护的长期记忆，**不做“我的画像”前端页面/入口/清除按钮**；`GET/DELETE /api/profile` 仅作为画像治理 API 保留（后台/账号/运维按需接入），不接前端 UI。
- 当前限制：售后退款/领券/地址行为已进入 `user_behavior_daily`，但仅类目偏好生成 `category_interest` 推断标签，其他行为暂只统计；语义记忆后台写入失败只记日志、无重试队列/重放机制；方案 B 暂不强制单独同意；Milvus 语义记忆已落地 user_memories 集合与回表校验，但真实全链路（LLM 摘要+embedding+Kafka）待联调；开放属性目前按 key/中文 label 精确归并，尚无 embedding 离线同义合并任务；`user_profile_evidence` 审计证据表未设上限，后续可按时间/用户归档。

---

## 三十二、经营看板 GMV 趋势图前端增强（2026-12-23）

### 1. 背景与范围

- 经营看板原有 `GET /api/admin/business/overview?days=` 后端已经返回 `daily[]`（`date / totalOrders / paidOrders / gmv / refundAmount`），页面只有统计卡片与“每日趋势”表格 + 条形条，没有真正的趋势图。
- 本轮仅改前端静态资源，不改 Java Controller / Service / Repository、不改 API 契约与数据库：
  - `src/main/resources/static/admin/components/business.js`
  - `src/main/resources/static/admin/admin.css`
- 页面顶部已有的“今天 / 近 7 天 / 近 30 天 / 近 90 天”选择器继续复用现有 `AdminAPI.businessOverview(days)`，无新增接口。

### 2. GMV 趋势图实现

- 新增“GMV 趋势”面板，位置在经营统计卡片之后、订单结构之前。
- 数据与口径：
  - 每个点取自 `overview.daily[i].gmv`（按订单创建日、已支付订单 `pay_amount` 合计，**未扣退款**，与原有卡片/说明一致）；
  - 悬停/聚焦信息同时展示当日 GMV、净收入（当日 `GMV - refundAmount`）、退款、支付订单、下单总数；
  - 展示期间 GMV、日均 GMV、峰值日期与峰值 GMV，均由现有 `daily` 在前端计算，不引入新口径。
- 图表能力：
  - 原生 SVG 折线 + 面积渐变，不引入外部图表依赖/CDN；
  - 自适应 Y 轴：4 段 nice scale，金额按量级压缩为 `¥1.2万 / ¥1.2亿`，保证不截断折线，0 值有兜底刻度；
  - 自适应 X 轴：1/7/30/90 天按标签密度抽样，首尾日期始终保留；单日数据点居中显示，不出现除零/坐标错位；
  - 数据点：≤31 天显示每日圆点，90 天隐藏常规点但保留悬停/键盘高亮点，避免视觉噪音；
  - 交互：鼠标移动、点击、触屏滑动（touchstart/touchmove）、键盘聚焦进入；
  - 键盘：`←/→` 移动当日高亮，`Home/End` 跳首尾，`Esc` 清除；SVG 带 `tabindex` 与动态 `aria-label`；
  - 高亮态：虚线竖向参考线、高亮外环/圆点、HTML 浮层（按位置左右夹紧避免溢出）；
  - 空态：所选区间全部 GMV 为 0 时显示“所选区间暂无已支付 GMV”，不展示误导性高亮/浮层；无 daily 数据时显示“暂无趋势数据”；
  - 宽度较窄时 `.biz-chart-inner` 最小宽度 640px，由外层横向滚动，保证坐标文字可读。
- 原有“每日趋势”明细表、统计卡片、订单结构、Top 5、售后分布、运营快照全部保留，便于无障碍读取精确数值与下钻核对。
- `admin.css` 新增 `.biz-chart-*` 样式（网格线、面积、折线、点位、高亮、浮层、空态、focus-visible 轮廓）；沿用经营看板现有暖色主色与卡片视觉体系。

### 3. 验证

- `node --check src/main/resources/static/admin/components/business.js` 通过。
- 使用仓库 `vendor/vue.global.prod.js` 在 Node 沙箱中编译新 `AdminBusiness` 模板：`TEMPLATE_COMPILE_OK`（无模板语法错误）。
- 对 `chartData/chartSummary` 做数据 smoke test：1、7、30、90 天以及全 0、空数组均无 `NaN/Infinity`；单日点居中、7 天 4 个 X 标签、30/90 天上限 7 个 X 标签、Y 轴刻度递增。
- 未执行真实浏览器点击/悬停视觉验收与移动端真机验收；当前 8080 前后端无需重启 Java，刷新后台页面即可加载新静态文件（浏览器需清缓存）。

### 4. 未做 / 边界

- 仍只支持 1/7/30/90 天固定区间，没有小时粒度与自定义日期范围（需后端新增聚合接口，本轮按前端任务边界未改后端）；
- 没有新增 GMV 口径筛选（如扣除退款/仅秒杀/仅普通订单）；当前按现有口径展示，浮层补充净收入、退款、订单数；
- 真实 8080 浏览器验收待做；若页面未更新，确认重启或刷新静态资源缓存。

---

## 三十三、Python Agent 三层意图路由（阶段一，2026-12-23）

### 1. 范围与决策

- 用户确认：Agent 清单 = 导购 / 订单 / 售后 / 优惠券 / 账户(购物车/收藏/地址) / 闲聊其他；订单取消、确认收货等订单写操作归订单 Agent；地址/购物车/收藏归账户 Agent；
- **没有 embedding 召回就直接 clarify**；
- 阶段一：先加三层 router，每个 Agent 独立 prompt/tool 配置，执行图/写审批/UI 交接/安全门禁复用 graph1；
- 阶段二（未做）：拆独立子图/独立上下文、按 Agent 做更细槽位抽取与工具裁剪。

### 2. Python 实现（仅 Agent 服务改动，Java 无改动）

- `C:\agent-service\app\graph1\agents.py`：6 个 Agent 注册表（goals / allowed_tools / allowed_actions / examples / parser/planner/responder prompt 片段），覆盖全部 15 个 parser goal；
- `C:\agent-service\app\intent_rules.yaml`：L1 高精度确定性规则（售后 > 试算 > 优惠券 > 账户/地址 > 订单 > 导购 > 闲聊），优先级排序，命中短路；
- `C:\agent-service\app\graph1\router.py`：
  - L2 Milvus 新集合 `intent_examples`（1024 维/AUTOINDEX COSINE/VARCHAR id/agent/example/version）；Agent 示例首次启动自动 seed（`main.py` 预热，失败只告警）；用户 query 召回默认 topK=8 个示例 → 按 Agent 去重最多 3 个候选；
  - L2 无召回/embedding 或 Milvus 异常 → 直接 clarify，不调用 L3；
  - L3 LLM 仅能在 L2 候选中分类，结构化 `AgentRouteResult{agent,confidence,reason}`；agent 越界/异常/`confidence <= 0.80` → clarify；`> 0.80` 才路由；
  - clarify 生成确定性候选业务问题，经合成 Intent 进入既有 `clarify` 节点（`final_status=CLARIFIED`），不进入 parser/planner/工具；
- `app/graph1/graph.py` / `state.py` / `node.py`：
  - `build_graph(router=None)` 可选插入 router 节点，`router=None` 保持旧单图路径兼容；
  - 路由结果写入 State（agent/route_layer/route_confidence/route_candidates/route_clarify_question）；
  - parser/planner/responder 追加 Agent 独立 prompt；planner prompt 按 Agent 裁剪工具清单与 UI 卡片目录；planner 校验层强制 allowed_tools/allowed_actions（越权 planner_invalid reason=`agent_permission_denied`）；parser goal 越界 fail closed 到澄清；
  - 执行器、Tier A/B/C 写审批、UI 交接、证据门禁、画像/语义记忆注入均复用原 graph1；
- `runtime.py` 构造 IntentRouter（classifier_llm=llm.with_structured_output(AgentRouteResult)）并注入 graph；`main.py` 启动预热示例索引；
- `metrics.py` / `observability.py`：新增 `agent_intent_route_decisions_total{layer,agent,outcome}`、`agent_intent_route_duration_seconds{layer}`、`agent_intent_route_confidence`。

### 3. 验证与边界

- Python **22/22** 测试脚本通过；新增 `scripts/test_intent_router.py`：Agent 注册表/全 goal 覆盖/规则优先级、L1 短路、L2 无召回直接 clarify（不调 LLM）、L2 异常降级、topK 候选限制、L3 >0.80 路由与 0.80 边界 clarify、LLM 越界/异常 clarify、临时 Milvus Lite 索引 seed/召回/幂等、图集成 clarify 不进 parser/planner、Agent prompt/工具/卡片裁剪、planner 越权拒绝与 fallback；
- Java 测试仍为 **81/81**（本轮无 Java 改动）；
- 未执行：真实 LLM 路由/真实 embedding 端到端、真实完整 Milvus 索引重建脚本、规则/阈值离线评测集与校准、跨会话历史上下文路由；旧同步 `/agent/chat` 未接 router；
- 当前 Python 8000 需重启加载新 router/agents/rules；Java 8080 无需重启（本轮未改 Java）。

---

## 三十四、Agent 三层意图路由第二阶段（独立子图/独立上下文/槽位/工具参数裁剪，2026-12-23）

### 1. 用户确认口径

- 每个 Agent 使用**独立 checkpoint thread**（`conversation:{cid}:agent:{agent_id}`）；
- 公共 profile_extract 继续负责显式偏好/会话约束，Agent slots 只负责业务执行字段；
- 工具/参数违规硬拒绝，走既有 planner fallback/clarify，不静默忽略或自动补齐。

### 2. Python 实现（本轮无 Java 改动）

- `C:\agent-service\app\graph1\agent_slots.py`：6 个 Agent 专属槽位 schema（Shopping/Order/AfterSale/Coupon/Account/General）；动态 parser 模型 = Intent 公共字段 + slots；公共 explicit_preferences 抽取保留。
- `C:\agent-service\app\graph1\agents.py`：`tool_args`（工具名→允许参数集合）按 Agent 裁剪；`filter_focus_for_agent` 提供独立上下文焦点视图（优惠券仅约束、闲聊无业务焦点、其他保留所需商品焦点）。
- `C:\agent-service\app\graph1\graph.py`：`build_graph(fixed_agent=...)` 独立编译 Agent 子图；新增无 checkpointer 的 clarify 轻量图 `build_clarify_graph`。
- `C:\agent-service\app\graph1\node.py`：固定 Agent prepare、槽位 prompt、planner `allowed_args` 硬校验（`agent_arg_forbidden`）、clarify 节点、finalize 使用 `conversation_focus` 落盘完整会话焦点。
- `C:\agent-service\app\graph1\dispatcher.py`：`AgentDispatcher` 按 Agent 独立 thread；每轮先扫描挂起 HITL interrupt → 直接 resume 对应 Agent；无挂起才三层路由；clarify 走轻量图；新 Agent thread 用 DB 最近历史初始化，已有 thread 只追加当前消息；透传过滤后的 focus + 完整 conversation_focus + 公共 profile/memories。
- `C:\agent-service\app\graph1\runtime.py`：6 个 Agent 子图（独立 parser schema）+ clarify 图 + dispatcher；保留第一阶段统一图给 `get_graph()` 兼容，生产流式走 `get_dispatcher()`。
- `C:\agent-service\app\routes\stream.py`：`sse_events` 识别 dispatcher `resolve_run`，合并独立上下文；旧 FakeAgent/旧单图继续走 `prepare_run`。
- 测试：新增 `scripts/test_agent_subgraphs.py`；Python 全量 **23/23** 通过（阶段一 `test_intent_router.py` 同步增加 `tool_args` 覆盖与越权参数硬拒绝断言）；Java 仍为 **81/81**。

### 3. 当前边界 / 后续

- 独立 Agent thread 的跨 Agent 交接目前仅靠新 thread 用 DB 最近历史初始化 + Redis focus/Java 画像/语义记忆；已有 Agent thread 不会实时同步其他 Agent 的对话消息，后续需显式 handoff summary/事件机制；
- 子图仍复用 graph1 通用节点集合并按 fixed_agent/权限裁剪，不是完全不同的节点图；
- 真实 LLM 槽位抽取、真实 Postgres 多 thread HITL 端到端未执行（fake LLM + InMemorySaver 测试）；
- 当前 Python 8000 需重启加载 dispatcher/agent_slots；Java 8080 本轮无需重启。

### 4. 根因修复：L3 business / no_business 路由轴（2026-12-23）

- 现象：“我家养有一条拉布拉多犬”被 clarify 给出账户/导购/订单三类业务候选；
- 根因：L3 没有“非业务”输出轴，个人陈述被强制塞进 topK 业务候选；候选不匹配 → 低置信 clarify；clarify 又跳过 Agent parser，画像信息丢失；继续补 general 示例无法穷举个人信息表达。
- 修复（Python `router.py`/`dispatcher.py`/`state.py`/`router node`）：
  - `AgentRouteResult` 新增必需 `route: Literal["business","no_business"]`；L3 先判断是否有明确业务请求：
    - `no_business` → 直接 `general_agent`（不受 topK 业务候选限制、不应用 0.80 阈值；`confidence` 只记录判断置信度）；general_agent 公共 parser 仍负责 explicit_preferences，画像信息可正常落库；
    - `business` → 只能从 L2 topK 业务候选中选，`confidence > 0.80` 才路由，否则 clarify；候选都不匹配/agent 越界 → clarify；
  - L2 业务候选聚合排除 `general_agent`；无召回或召回异常仍按既有策略直接 clarify，不调用 L3；
  - `RouteDecision.route`、State/context `route_kind`、dispatcher no_business → general_agent 独立 thread。
- 测试：Python `test_intent_router.py` 新增 no_business（confidence=0.30 也直接 general、候选仅业务 Agent）、`test_agent_subgraphs.py` 新增 dispatcher no_business → general_agent 独立 thread/focus 为空/route_kind 断言；Python 全量 **23/23** 通过；Java 仍 **81/81**。
- 边界：clarify 业务路径仍跳过 Agent parser，画像抽取完全前移为独立公共 `profile_extract` 节点留待后续。

---

## 三十五、Elasticsearch 商品搜索升级（商品描述/详情字段 + ES 索引 + MySQL 降级 + 重建）（2026-12-24）

### 1. 用户确认的决策

用户确认三项决策后实施：

1. **允许改 Java 后端**（此前前端任务的“不改 Java 后端”约束在本轮由用户明确放开）；
2. **目标架构使用 Elasticsearch**；
3. **补商品描述/详情数据**。

### 2. 数据库迁移与商品内容

新增 [`docs/sql/product_search_es.sql`](C:/SalesWithAgent/SalesWIthAgent/docs/sql/product_search_es.sql)（幂等，本地 MySQL 已执行）：

- `products` 新增：
  - `description VARCHAR(1000) NULL`：商品描述/卖点；
  - `detail TEXT NULL`：商品详情；
- `product_search_doc` 投影扩展 `spec / description / detail`，与主数据同源；
- 存量商品回填：
  - `description`：`名称｜分类｜规格：规格` 的结构化基础描述（只填空值，不覆盖已维护内容；不含营销承诺）；
  - `detail`：商品名称/分类/规格/中性说明（“价格、库存与活动信息以页面展示为准”）；
- 将回填结果同步 upsert 到 `product_search_doc`，供旧 DB 投影/后续重建使用。

Java 商品主数据与接口扩展：

- `AdminProductDTO` / `AdminProductVO` / `ProductsVO` 新增 `description`、`detail`；
- `AdminProductRepository` 的选择/列表/新增/更新/映射/搜索投影 SQL 全部包含描述/详情；
- `AdminProductServiceImpl`：
  - 新增 `optionalText` 校验：去空白、空值落 `null`、描述上限 1000 字、详情上限 10000 字；
  - 后台商品创建/更新/删除保持原有搜索投影 upsert 逻辑，并在事务提交后注册 ES 索引同步；
- `ProductsRepository`：
  - `toProductsVO` 映射描述/详情；
  - MySQL 搜索降级 SQL 的 `q` 条件从 `name/category` 扩展为 `name/category/spec/description/detail`，仍使用参数化 LIKE 并转义 `%/_`；
  - 新增 `findByIds`（按 ES 命中顺序批量回表）、`findSearchDocumentsByIds`、`findAllSearchDocuments`（供 ES 文档构建/重建）。

前端适配：

- 后台商品管理 [`admin/components/products.js`](C:/SalesWithAgent/SalesWIthAgent/src/main/resources/static/admin/components/products.js)：
  - 新增/编辑表单增加“商品描述/卖点”“商品详情”多行输入，提交 payload 带上 `description/detail`；
  - 头部增加“重建搜索索引”按钮（仅 `products.manage` 权限可见），调用 `POST /api/admin/products/search/reindex`；
- `admin/api.js` 新增 `reindexProducts`；
- 商城 `api.js::mapProduct` 增加 `desc/detail` 映射；[`Detail.js`](C:/SalesWithAgent/SalesWIthAgent/src/main/resources/static/js/components/Detail.js) 在商品详情 tab 展示“商品描述”“商品详情”；
- `pages.css` 新增 `.pdp-desc/.pdp-detail` 样式（保留换行、无硬编码主题色外溢）。

### 3. Elasticsearch 搜索架构

新增 `Search` 包：

- `ProductSearchProperties`：绑定 `app.search.elasticsearch.*`，支持环境变量覆盖：
  - `enabled / url / index / username / password / connect-timeout-ms / request-timeout-ms / cooldown-seconds / shards / replicas / sync-on-startup`；
  - `application.yaml` 默认开启（`ELASTICSEARCH_ENABLED=true`）、地址 `http://127.0.0.1:9200`、索引 `products_search_v3`（v3 映射含 analysis-pinyin 字段，并修正拼音误召回/默认相关性排序，见第三十六、三十七节）；ES 未启动时搜索自动降级 MySQL，不阻断首页/详情。
- `ElasticsearchProductIndexClient`（JDK `HttpClient` + ES REST API，不新增 ES Java SDK 依赖）：
  - 自动 `HEAD` 检查/`PUT` 创建索引；
  - 索引 mapping：`name/spec/description/detail` 使用 ES 内置 `cjk` 分析器，`name` 附 `keyword` 子字段，`category` 为 keyword，`price/sales/stock/id` 数值字段，`dynamic=false`；
  - 查询 DSL：
    - `q`：`multi_match`，字段权重 `name^4 / category^2 / spec^2 / description^1.5 / detail^1`；
    - `operator=or` + `minimum_should_match=60%`（适配中文 cjk bigram，避免长词组被 AND 误杀）；
    - `fuzziness=AUTO`（拼写容错）；
    - `cat`：`term category` 精确过滤；
    - `sort`：白名单 `price/sales/id` + `order`，非 id 排序追加 id 作为稳定 tie-breaker；
    - `from/size` 分页，`track_total_hits=true`，`_source=false` 只取命中 id；
  - `upsert`/`delete`：单文档写入/删除（`refresh=wait_for`）；
  - `rebuildAll`：分块 `_bulk` 写入 + `_refresh` + `delete_by_query` 清理旧文档；
  - 失败/超时/非 2xx：抛出 `ProductSearchUnavailableException` 并进入冷却窗口（默认 30s），避免 ES 宕机时每个请求都等待连接超时；`resetCircuit()` 供人工重建跳过冷却；
  - 支持 Basic Auth（可选）。
- `CatalogProductSearchService`（搜索编排；命名避免与 Agent 包既有 `ProductSearchService` bean 冲突）：
  - 仅当 `q` 非空时走 ES；无关键词浏览仍走原 MySQL 分页，降低迁移期间首页风险；
  - ES 命中只返回 id + total，按顺序调用 `ProductsRepository.findByIds` 回表补齐最新商品 VO；
  - ES 未启用/冷却中/请求失败/命中 id 全部回表为空 → 自动降级 MySQL LIKE；
  - **ES 零命中时再校验一次 MySQL**：若 MySQL 有结果则返回降级结果并记 `mysql_fallback`（防止新部署索引未重建时搜索框误显示“没有商品”）；MySQL 也无结果才返回空；
  - 记录 Micrometer 指标：`product.search.requests{mode=es|mysql_fallback,outcome=success|error}`、`product.search.latency`。
- `ProductSearchIndexService`：
  - `syncAfterCommit(productIds)` / `deleteAfterCommit(id)`：事务提交后再写/删 ES，事务回滚不会污染索引；
  - 同步失败只记 `product.index.operations{sync|delete|rebuild,outcome=error}` 与日志，不阻断商品主数据事务 / Outbox 消费；
  - `rebuildAll()`：全量读取商品投影文档，调用 ES bulk 重建；失败抛 `BizException` 给管理接口提示；
- `ProductSearchStartupSync`：`sync-on-startup=true` 时启动后全量重建，默认关闭；
- `Outbox/SearchIndexConsumer`：
  - 搜索投影 SQL 增加 spec/description/detail 字段；
  - 订单事件更新销量/库存后通过 `syncAfterCommit` 同步 ES；
- `AdminProductController` 新增 `POST /api/admin/products/search/reindex`（`PRODUCT_MANAGE` 权限，全部管理员/运营可用），返回重建商品数量，供首次建索引/ES 恢复/映射升级使用；
- `ProductsServiceImpl.pageProduct` 改为委托 `CatalogProductSearchService.search`。

本地 Elasticsearch 编排：

- 新增 [`docs/docker-compose.elasticsearch.yml`](C:/SalesWithAgent/SalesWIthAgent/docs/docker-compose.elasticsearch.yml) 与 [`docs/elasticsearch/Dockerfile`](C:/SalesWithAgent/SalesWIthAgent/docs/elasticsearch/Dockerfile)：Elasticsearch 8.17.0 单节点并通过 Dockerfile 安装 analysis-pinyin 8.17.0 插件（本地开发 `xpack.security.enabled=false`，512m 堆）；生产应启用认证/TLS 并覆盖 `ELASTICSEARCH_USERNAME/PASSWORD`。

### 4. 测试与验证

- 新增 `ElasticsearchProductIndexClientTest`（1 例，JDK HttpServer 模拟 ES）：
  - 索引 mapping 创建、description/detail/cjk 字段、查询 DSL（多字段权重/模糊/分类过滤/排序/分页）、文档 upsert/delete、不重复创建索引；
- 新增 `ProductSearchServiceTest`（7 例）：
  - ES 成功按检索顺序回表、ES 零命中/未就绪时 MySQL 保护、ES 异常降级、冷却期不再调 ES、无关键词走 MySQL、ES 命中 id 全部失效时降级、以及零命中但 MySQL 有结果的降级；
- 新增 `ProductSearchIntegrationTest`（2 例，真实 MySQL，`app.search.elasticsearch.enabled=false`）：
  - 商品 description/detail 创建/更新/详情回读与长度校验；
  - MySQL 降级搜索可分别命中 name 之外 category/spec/description/detail；
- 新增 `ProductSearchElasticsearchIntegrationTest`（1 例，真实 ES；ES 未启动自动 `Assumptions` 跳过，使用独立索引 `products_search_it` 并清理）：
  - 实际 ES 8.17 mapping 创建、全量重建（本次 2200 商品）、按 detail 字段“商品说明”召回、`q=手机 + cat=手机 + price desc` 过滤排序回表验证；
- 更新 `AdminMallServiceIntegrationTest`：商品 CRUD 覆盖 description/detail 创建/更新回读；
- 前端 `node --check`（products.js/api.js/Detail.js/admin api.js）与 Vue 模板编译（business.js、admin/products.js、Detail.js）全部通过；
- **Java 全量测试 92/92 通过（23 个测试类，0 failure / 0 error，0 skipped；运行本机临时 ES 8.17.0 容器）**；
- 临时 ES 容器 `saleswithagent-es-test` 验证后已删除；本地当前默认索引 `products_search_v3` 尚未建立，需启动带 analysis-pinyin 的 ES 后调用重建接口或开启 `ELASTICSEARCH_SYNC_ON_STARTUP=true`；未执行真实浏览器/8080 页面联调。

### 5. 实施边界 / 后续

- 当前 ES 索引已实现中文 cjk 分词、多字段权重、分类过滤、排序、模糊容错与描述/详情检索；拼音已按用户确认的 analysis-pinyin 插件方案落地（见第三十六节）；同义词词典仍未配置（ES 自带 synonym filter，缺词典来源/update 机制与索引重建流程）；
- 用户已确认搜索架构边界：**商城搜索框走 ES；商品浏览、秒杀列表继续 MySQL**；Python Agent 语义检索仍走既有 Milvus + `/internal/products/search` 链路，不纳入本轮统一；
- ES 索引映射/字段变更后必须执行重建接口，否则旧 index mapping 不会自动迁移；ES 不可用/索引未就绪时已保证自动降级 MySQL 与零命中回查 MySQL；
- 搜索效果评测集、NDCG/Recall 离线评估、索引延迟看板尚未建设；当前已提供请求/延迟/索引操作指标。

---

## 三十六、ES 拼音检索落地（analysis-pinyin 插件 + 索引 v2）（2026-12-24）

> 注：第三十七节修复了 v2 拼音检索导致“男装夏”全库误召回与默认按 id 排序的问题；默认索引已升级为 `products_search_v3`，以第三十六、三十七节合并后的 v3 口径为准。

### 1. 用户确认的边界

用户确认：

1. **商城搜索框走 ES**；
2. **商品浏览、秒杀列表继续 MySQL**（不把秒杀列表/首页浏览迁入 ES）；
3. **拼音方案使用 ES 插件 analysis-pinyin**。

### 2. ES 插件与本地编排

- 新增 [`docs/elasticsearch/Dockerfile`](C:/SalesWithAgent/SalesWIthAgent/docs/elasticsearch/Dockerfile)：
  - 基于 `docker.elastic.co/elasticsearch/elasticsearch:8.17.0`；
  - 安装 `analysis-pinyin` 8.17.0（`bin/elasticsearch-plugin install --batch https://get.infini.cloud/elasticsearch/analysis-pinyin/8.17.0`）；
- [`docs/docker-compose.elasticsearch.yml`](C:/SalesWithAgent/SalesWIthAgent/docs/docker-compose.elasticsearch.yml) 改为 build 自定义镜像 `saleswithagent/elasticsearch:8.17.0-pinyin`，本地仍单节点、`xpack.security.enabled=false`、512m 堆；
- 生产环境：自定义镜像构建时可替换插件下载地址/版本，开启 ES 认证/TLS 并覆盖 `ELASTICSEARCH_USERNAME/PASSWORD`；插件版本必须与 ES 版本严格一致。

### 3. 索引 mapping 与查询改造

`ElasticsearchProductIndexClient`：

- 索引 mapping 版本默认升级为 `products_search_v2`（v1 无拼音分析链，旧索引不会被自动迁移；需重建/切换环境变量）。
- `settings.analysis` 新增：
  - `pinyin_tokenizer`（type=pinyin）：保留首字母、全拼、joined 全拼、首字母（非分离）；`keep_original=false`；`lowercase=true`；
  - `pinyin_edge_ngram`（edge_ngram 1..40）用于索引侧前缀，支持 `jiangzao` 命中索引中的 `jiangzaoerji` 前缀集合；
  - 索引 analyzer `product_pinyin_index`（pinyin tokenizer + lowercase + edge_ngram）；
  - 查询 analyzer `product_pinyin_search`（pinyin tokenizer + lowercase，不做 edge_ngram，避免查询侧前缀爆炸）。
- `name / spec / description / detail / category`：
  - 主字段仍用内置 `cjk` 分析器；
  - 均增加 `.pinyin` 子字段（`product_pinyin_index` / `product_pinyin_search`）；
  - `name`、`category` 保留 `.keyword` 精确子字段；分类过滤从 `term category` 改为 `term category.keyword`（与 text+keyword 映射匹配）。
- 查询 `multi_match` 字段权重扩展为：
  ```text
  name^4, name.pinyin^3.5,
  category^2, category.pinyin^2,
  spec^2, spec.pinyin^1.5,
  description^1.5, description.pinyin^1,
  detail^1, detail.pinyin^0.5
  ```
- 现有 `fuzziness=AUTO`、`minimum_should_match=60%`、分类精确过滤、价格/销量/id 排序、分页保持；拼音字段共享同一查询体。
- `ProductSearchProperties` / `application.yaml` 默认索引改为 `products_search_v2`。

分析器实测（在带插件的 ES 8.17.0 上通过 `_analyze` 验证）：

```text
product_pinyin_index [降噪耳机]
  => 前缀 j/ji/jia/jian/jiang、全拼 zao/er/ji、joined jiangzaoerji、首字母 jzej 等
product_pinyin_search [jiangzao] => jiang, jiangzao, zao
product_pinyin_search [jzej]     => j, jzej, ze
product_pinyin_search [jiangzaoerji] => jiang, jiangzaoerji, zao, er, ji
```

因此搜索框输入全拼 `shouji`、首字母 `sj`、拼音片段 `jiangzao` 可命中中文商品名/分类/规格/描述/详情中的对应字段。

### 4. 测试与验证

- `ElasticsearchProductIndexClientTest` 更新：
  - mapping 断言包含 `pinyin_tokenizer / product_pinyin_index / product_pinyin_search / edge_ngram`；
  - 查询字段断言包含 `name.pinyin^3.5 / description.pinyin^1 / detail.pinyin^0.5`；
  - 分类过滤断言改为 `category.keyword`。
- `ProductSearchElasticsearchIntegrationTest` 更新（真实 ES + analysis-pinyin 插件）：
  - 建索引并全量重建 2200 商品；
  - 校验中文详情检索；
  - 校验 `q=手机 + cat=手机 + price desc`；
  - 新增拼音直接 ES 断言：`q=shouji`（全拼）与 `q=sj`（首字母）均有命中，且经过搜索服务回表可返回结果；
  - 临时 ES 使用自定义 build 镜像验证，结束后已删除容器。
- Java 全量测试 **92/92 通过（23 个测试类，0 failure / 0 error / 0 skipped，运行带 analysis-pinyin 的 ES 8.17.0 容器）**；其中 ES 相关：`ElasticsearchProductIndexClientTest` 1/1、`ProductSearchServiceTest` 7/7、`ProductSearchElasticsearchIntegrationTest` 1/1 通过；
- 用户确认的其他边界不变：无关键词浏览/秒杀列表继续 MySQL；商城搜索框 q 走 ES + MySQL 降级；Agent 语义检索仍是既有 Milvus 路径。

### 5. 后续未做

- 同义词词典（analysis synonym filter + 词典来源/更新机制 + 索引重建）尚未配置；
- 搜索效果离线评测集（拼音/同义词/错字/分类查询的 NDCG/Recall）尚未建设；
- 真实浏览器/8080 页面联调未执行；本地需使用带 analysis-pinyin 的 ES 镜像启动后重建 `products_search_v2`；
- 若线上已有旧 `products_search` 索引，新版本默认不会复用旧 mapping；需重建到 `products_search_v2` 或由运维删除旧索引后重建。

---

## 三十七、搜索“男装夏”误召回手机问题修复（2026-12-24）

### 1. 现象

商城搜索框输入中文“男装夏”，返回大量手机等无关商品；首屏几乎都是低 id 手机。

### 2. 根因定位（在运行中的 `products_search_v2` 上复现）

直接对 `products_search_v2` 执行原查询 DSL，得到：

```text
原查询（multi_match + 全部 pinyin 字段 + fuzziness=AUTO） total = 2200（全库命中）
将 fuzziness 改为 0： total = 1017（仍大量误命中）
仅保留 cjk 字段（含 fuzzy）： total = 0
仅保留 pinyin 字段（含 fuzzy）： total = 2200
```

分析器输出：

```text
product_pinyin_search [男装夏] => nan, nanzhuangxia, nzx, zhuang, xia
cjk [男装夏] => 男装, 装夏
```

三个叠加问题：

1. **中文查询被送入拼音字段**：`男装夏` 经 pinyin 分析拆成 `nan / zhuang / xia / nzx / nanzhuangxia` 等音节/首字母片段；商品名称、分类、规格、描述、详情都建了 `.pinyin` 字段，且描述/详情回填含通用说明文本，导致“装/限/男”等任何拼音片段都能命中大量无关商品；
2. **拼音字段使用 `edge_ngram(min=1)` + `fuzziness=AUTO`**：索引侧生成大量单字母/短前缀 token，查询侧 fuzzy 再把 `xia` 模糊匹配到 `xin`、`xian` 等，几乎覆盖全部商品详情；`minimum_should_match=60%` 也挡不住；
3. **关键词搜索默认排序是 `id asc`**：即使命中了 2200 个商品，默认按 id 排序而不是相关性排序，所以首屏全部是低 id 手机，掩盖了相关性结果。

### 3. 修复方案

#### 3.1 中文查询不查拼音字段

`ElasticsearchProductIndexClient.buildSearchBody` 改为按查询内容构造 `bool.should`：

- 分支 1（始终）：原文词法 `multi_match`，字段仅 `name/category/spec/description/detail`（cjk），保留 `fuzziness=AUTO`、`minimum_should_match=60%`；
- 分支 2（仅当查询不包含 CJK 字符时）：拼音 `multi_match`，字段仅 `name.pinyin^3.5 / category.pinyin^2 / spec.pinyin^1.5`，`operator=and`，不启用 fuzzy；
- `minimum_should_match=1` 表示两个分支任一命中即可；
- 中文查询（包含 CJK）只走原文词法分支，不再产生拼音音节误召回。

#### 3.2 拼音索引只保留短字段，收紧分析边界

- `name / category / spec` 保留 `.pinyin` 子字段；
- `description / detail` 不再建立 `.pinyin` 字段（长文本拼音会制造大量前缀噪声与通用文本误命中）；
- `edge_ngram` `min_gram` 从 1 调整为 2（不生成单字母前缀）；
- `product_pinyin_search` 查询分析器从 `pinyin tokenizer` 改为 `whitespace + lowercase`：用户输入 `shouji / sj / jiangzao` 整体作为一个词与索引前缀匹配，不再在查询侧拆音节；
- 分类精确过滤继续使用 `category.keyword`；查询字段权重收敛为原文 5 字段 + 拼音 3 字段。

#### 3.3 默认按相关性排序

- 关键词搜索 `sort` 为空或 `def` 时，ES 排序改为 `_score desc, id asc`；
- 显式选择 `price/sales` 排序时保持原行为并带 id tie-breaker；
- 原文搜索与拼音搜索的命中分数都参与相关性排序，不再按 id 升序把手机顶到首屏。

#### 3.4 索引版本升级

拼音 mapping 再次变化，默认索引名从 `products_search_v2` 升级为：

```text
products_search_v3
```

旧 v2 索引不会被自动迁移；需重启 Java 后重建 v3，或设置 `ELASTICSEARCH_PRODUCT_INDEX` 指向新索引。

### 4. 验证

- `ElasticsearchProductIndexClientTest` 增加 1 例（共 2 例）：
  - 中文查询只生成原文词法分支，字段不含 `.pinyin`；
  - 拉丁查询生成“原文 + 拼音”两个 should 分支，拼音分支无 fuzzy、无 description/detail 拼音字段，默认排序为 `_score` + `id`；
  - mapping 包含 `whitespace`、`min_gram=2`、`analysis-pinyin` 分析器；
- `ProductSearchElasticsearchIntegrationTest` 增加回归：
  - 中文“男装夏”直接 ES 查询 `total < 500` 且回表结果不含手机类目（旧逻辑为 2200）；
  - 全拼 `shouji`、首字母 `sj` 仍正常命中；
  - 全量测试 **93/93 通过（23 个测试类，0 failure / 0 error）**，使用本地运行中的 pinyin ES 容器（`saleswithagent-elasticsearch`，测试只使用独立 `products_search_it` 并清理，不触碰用户已有 v2 索引）；
- 未执行真实浏览器/8080 页面联调。

### 5. 生效步骤

当前正在运行的 Java 进程仍是旧字节码，且 ES 里现有的是 `products_search_v2`。需要：

1. 重启 Java 应用加载新代码（默认索引变为 `products_search_v3`）；
2. 用管理员账号登录，在后台商品管理点击“重建搜索索引”，或调用：
   ```text
   POST /api/admin/products/search/reindex
   ```
   （或在重启时临时设置 `ELASTICSEARCH_SYNC_ON_STARTUP=true`）；
3. 确认 ES 中存在 `products_search_v3` 后再搜索“男装夏”；
4. 旧 `products_search_v2` 可按需删除，避免误用/占用磁盘。

> 说明：本轮没有删除用户正在运行的 `saleswithagent-elasticsearch` 容器，也没有触碰其中的 `products_search_v2` 数据。

---

## 三十八、单仓迁移：agent-service 并入 Java 仓库（2026-12-24）

### 1. 现状与目标

- 迁移前：Java `C:\SalesWithAgent\SalesWIthAgent` 与 Python `C:\agent-service` 是两个独立 Git 仓库；GitHub Actions 需跨仓 checkout（`AGENT_SERVICE_REPOSITORY` / `JAVA_REPO_REPOSITORY` + Token）才能完成政策门禁。
- 迁移后：Python 整体位于本仓库 `agent-service/` 子目录，与 Java 同仓、同分支、同 PR；`agent-service/.docs/` 按约定保留；旧的 `C:\agent-service` 只剩空目录占位；本地开发统一使用 `C:\SalesWithAgent\SalesWIthAgent\agent-service`。
- **Java 业务源码未改**：Controller / Service / Repository / 前端静态资源均未触碰；仅调整仓库结构、忽略规则、CI 与 Python 侧路径解析。

### 2. 改动清单

| 位置 | 改动 |
|---|---|
| `agent-service/` | 导入 Python 服务源码（app / scripts / ops / requirements.txt 等）；移除原独立 `.git`（备份在仓库外）；删除嵌套 `agent-service/.github`，避免 GitHub 忽略嵌套 workflow |
| `agent-service/.env` / `.gitignore` / `.env.example` | `.env` 不进版本库（本地保留）；新增 `agent-service/.gitignore`（`.env`、`.venv/`、`__pycache__/`、`data/`、`*.log`、`.idea/`、`.jbeval/`、`.acl-repair/`、报告 JSON 等）；新增 `.env.example`（只列 key，不含值） |
| 根 `.gitignore` | Python 规则保留并补充 `agent-service/data/` |
| `agent-service/app/milvus.py` | Milvus Lite URI 不再硬编码 `C:/agent-service/data/milvus.db`，改为按 `__file__` 推导到 `agent-service/data/milvus.db` |
| `agent-service/app/policy_governance.py` | `resolve_java_root` 增加单仓根目录候选 `ROOT.parent`，保留旧布局兼容回退 |
| `agent-service/scripts/test_policy_governance.py`、`test_ui_action_registry.py` | 更新单仓路径：workflow 断言指向根 `.github/workflows/policy-governance.yml`，前端契约文件优先取 `ROOT.parent/src/.../SupportView.js` |
| `agent-service/ops/policy/README.md` 与脚本 docstring | 本地命令 `--java-root` 改为 `..`；CI 说明更新为单仓 workflow |
| `.github/workflows/policy-governance.yml` | Python 政策门禁并入 Java 现有 workflow：单次同仓 checkout；移除跨仓变量/Token 与跳过分支；触发路径合并 Java + Python 治理路径；`working-directory: agent-service`、`--java-root ..`；artifact 上传 `agent-service/data/policy_*.json` |
| `agent-service/.docs/` | 按用户要求保留（Python 侧完成清单/演进路线/接入指引） |

### 3. 验证

- `python scripts/test_policy_governance.py`：通过（版本同步、规则冲突分析、门禁工作流 YAML 解析、发布 dry-run 指引）。
- `python scripts/test_ui_action_registry.py`：通过（新路径下成功读取 Java `SupportView.js` 前端契约）。
- `python scripts/ci_policy_gate.py --java-root .. --eval-report data/policy_eval_report.json --json-report data/policy_governance_report.json`：PASS；版本三处一致 `2026-12-21.2`，Python/Java 规则 12/12 对齐，`shadowed=0 unreachable=0 same_priority=0 overlap=19`，政策回归 28/28 通过。
- `python scripts/check_policy_version_sync.py --java-root ..`：OK（三处版本一致）。
- 未执行：Java 测试套件（本次未改 Java 源码）、真实 GitHub Actions 首次运行（推送后验证）。

### 4. 迁移操作记录与待办

- 本地保留的原始改动：Java `docs/视觉方案对比` 的未提交修改已 `git stash`，stash 名称 `wip: docs visual comparison before monorepo migration 2026-12-24`，未混入本次迁移提交。
- 迁移前备份（仓库外）：`agent-service` 源码压缩包、原独立 `.git`、旧空壳 `C:\SalesWithAgent\agent-service` 目录。
- 待办：推送 `chore/merge-agent-service` 并创建 PR；CI 首跑通过后合并；合并后可在 GitHub Settings 清理原跨仓变量/Secrets（`AGENT_SERVICE_REPOSITORY` / `AGENT_SERVICE_REF` / `AGENT_SERVICE_TOKEN` / `JAVA_REPO_REPOSITORY` / `JAVA_REPO_REF` / `JAVA_REPO_TOKEN`）；若旧独立 Python GitHub 仓仍存在，后续归档停用。

---

## 三十五、Agent UI action 显式请求门禁与画像落库解耦（2026-12-24）

- 现象：“我家养有一条拉布拉多犬”返回“操作引导信息校验异常”；checkpoint：general_agent/no_business，parser 已抽 `pet=拉布拉多犬`，planner 幻觉 `ui_action=help_feedback` 且 `plan=[]`；responder 正常闲聊未按卡片引导，`ui_action_answer_guard` 判 missing_handoff_instruction/missing_user_confirmation_guidance → fallback；FAILED 使偏好未落库。
- 根因：纯 open_page action 只校验参数/证据，不校验用户是否明确请求；general_agent 无条件暴露 help 卡片；profile 落库绑定回答成功状态。
- Python 修复（Java 无改动）：
  - 新增 `ui_action_requests.py`：所有启用 action 声明用户明确请求文本模式（help_feedback→反馈/意见/建议等；help_report→举报等），未知 action 拒绝；
  - planner 按当前消息 + intent slots 计算 requested_ui_actions，只把明确请求的 action 放进 prompt 目录；policy 明确“没有明确 action 时 ui_action 留空、按闲聊回答”；
  - planner 即使输出未请求 action，在进入 responder 前确定性丢弃并记日志，不触发回答校验 fallback；verify_evidence 两处 gate 前再次兜底；
  - finalize 的显式偏好落库移出成功状态判断，FAILED 轮次也保存已通过证据/敏感校验的 explicit_preferences；focus 仍只在成功/澄清/取消更新；
  - 回归：`test_agent_subgraphs.py` 覆盖幻觉 help_feedback 丢弃、明确请求反馈才下发；`test_profile_memory.py` 覆盖失败轮次仍保存偏好；Python 全量 **23/23** 通过。
- 当前 Python 8000 需重启加载新门禁；本轮 Java 8080 无需重启。

---

## 三十九、客服头像替换（2026-12-24）

### 1. 改动

用户提供新的动漫客服女孩头像，替换官方客服页面内的客服头像展示。

- 新增静态资源：`src/main/resources/static/img/support-avatar.png`
  - 由用户上传的 1254×1254 原图裁量不变等比缩放为 256×256 PNG（Pillow LANCZOS + optimize），文件约 112 KB，适配头像 28–44px 展示且避免加载 1.8MB 原图；
  - 仅作为静态头像资源，不涉及后端头像字段。

### 2. 前端接入

- `src/main/resources/static/js/components/SupportView.js`：
  - 新增常量 `SUPPORT_AGENT_AVATAR = 'img/support-avatar.png'`；
  - 新增 `agentAvatar(conversation)`：优先使用会话返回的 `conversation.avatar`，为空时使用新客服头像；当前后端 `SupportVO` 没有头像字段，因此实际全部展示新头像；
  - 替换三处原本显示 `agentInitial(conversation.name)` 首字的头像位置：
    1. 左侧客服会话列表头像；
    2. 聊天区顶部客服头像；
    3. 客服消息气泡左侧头像；
  - 保留在线/忙碌/离线状态点与未读消息角标（`.support-presence`、`b`）在头像上的叠放。
- `src/main/resources/static/css/pages.css`：
  - 新增 `.support-avatar-img`：填满头像容器、`object-fit: cover`、`border-radius: inherit`、`background: var(--card)`；
  - 原有 `.support-avatar` 尺寸（列表 42px、头部 44px、消息 32px、移动端 28–38px）不变，状态点/角标位置不变。
- 未改 Java 后端、未改接口字段。

### 3. 验证

- `node --check src/main/resources/static/js/components/SupportView.js` 通过；
- 使用仓库 `vendor/vue.global.prod.js` 在 Node 沙箱编译 `SupportView` 模板：`TEMPLATE_COMPILE_OK`；
- 头像 PNG 回读确认 256×256、约 112KB，预览正常；
- 未执行真实浏览器页面截图验收；刷新商城主页/官方客服页即可加载新头像（浏览器需清缓存或强刷）。

---

## 四十、客服头像由后端下发（agentAvatar，2026-12-24）

### 1. 背景

第三十九节头像替换后，前端已经按 `conversation.avatar` 优先展示、缺失时回退 `img/support-avatar.png`；但 `SupportVO` 只有 `id/title/lastMessage/lastAt`，接口不返回 `agentAvatar`，前端的接口头像分支实际永远走不到。用户明确要求“后端新增客服头像”。

### 2. 实现

客服头像是平台级单一官方 Agent 的展示属性，不是每个用户会话各自的数据，因此本轮放在后端配置统一注入，不新增 `agent_conversations` 表字段（避免同一头像复制到每个会话行、后续改头像需全表更新）：

- `VO/SupportVO` 新增 `agentAvatar` 字段；`GET /api/support/conversations` 返回的每个会话项都会带 `agentAvatar`；
- `Service/Impl/SupportServiceImpl` 新增：
  ```java
  @Value("${app.support.agent-avatar:img/support-avatar.png}")
  private String agentAvatar;
  ```
  `getConversations` 从 Repository 取分页后统一为每条 `SupportVO` 注入 `agentAvatar`；
- `application.yaml` 新增：
  ```yaml
  app:
    support:
      agent-avatar: ${SUPPORT_AGENT_AVATAR:img/support-avatar.png}
  ```
  默认即第三十九节的头像静态路径，可通过 `SUPPORT_AGENT_AVATAR` 环境变量覆盖；
- 前端无需改动：`api.js::mapSupportConversation` 已读取 `c.agentAvatar` 映射为 `avatar`，`SupportView.js::agentAvatar()` 优先使用接口值、为空回退静态路径，会话列表/聊天头部/客服消息头像三处自动使用后端下发值；
- 未新增数据库列、未改动 `SupportRepository` SQL、未改动消息/会话持久化逻辑。

### 3. 验证

- 新增 `SupportConversationAvatarIntegrationTest`（真实 MySQL，事务回滚）：
  - 插入会话后调用 `SupportService.getConversations`，断言 `SupportVO.agentAvatar == "img/support-avatar.png"`；
- `SupportConversationAvatarIntegrationTest` 1/1、`SupportRepositoryExtraIntegrationTest` 4/4 通过；
- 后端改动需重启 Java 进程后 `/api/support/conversations` 才会返回 `agentAvatar`；未重启前前端仍按静态回退显示新头像。

---

## 四十一、官方客服聊天背景设置（2026-12-24）

### 1. 改动

用户提供聊天背景图，应用到官方客服对话消息区域。

- 新增静态资源：`src/main/resources/static/img/support-chat-bg.webp`
  - 上传原图 2590×1619 WebP（约 31KB），保持原尺寸/质量直接复用到静态目录，避免重复压缩损失；
- `src/main/resources/static/css/pages.css`：
  - `.support-messages` 增加背景：
    ```css
    background-color: var(--card);
    background-image: url('../img/support-chat-bg.webp');
    background-repeat: no-repeat;
    background-position: center;
    background-size: cover;
    background-attachment: scroll;
    ```
    - 仅作用于消息滚动区，不覆盖左侧会话列表、顶部会话头、底部输入区；
    - `background-attachment: scroll` 让背景固定在聊天视口，消息滚动时不跟随内容移动；
    - `background-color: var(--card)` 作为图片加载失败时的兜底色；
  - 深色主题（`[data-theme="dark"]` 以及 `prefers-color-scheme: dark` 且未显式 light）增加半透明深色遮罩：
    ```css
    linear-gradient(rgba(21,23,20,.82), rgba(21,23,20,.82)), url('../img/support-chat-bg.webp')
    ```
    保证深色模式下空态/提示文字对比度，同时保留背景图案。
- 未改 Java 后端、未改会话接口和消息逻辑；仅前端静态 CSS/图片资源变更。

### 2. 验证

- 静态背景文件存在且可解码：WEBP 2590×1619，约 31KB；
- CSS 路径 `../img/support-chat-bg.webp` 从 `static/css/pages.css` 解析到 `static/img/support-chat-bg.webp`，与上传资源一致；
- 未执行真实浏览器截图验收；刷新官方客服页面并强刷 CSS 缓存后可见新背景（如运行中的 Java 进程缓存静态资源，需要重新构建/重启或 devtools 重载）。

---

## 四十二、品牌更名为“深星空”（2026-12-24）

### 1. 改动范围

将项目内旧品牌名统一替换为“深星空”，包括前端品牌展示、客服演示数据、Python Agent 系统提示词、文档及数据库已有数据。

#### 前端静态资源

- `src/main/resources/static/index.html`：
  - `<title>`、顶部“欢迎来到深星空”、页脚 `深星空 · 商品、订单与账户数据由服务端提供`；
  - Logo：`深<b>星空</b>`（保留原 `.logo` 及 `b` 高亮/流光样式）；
  - 英文副标：`SHENXINGKONG SELECT`；
- `src/main/resources/static/js/components/SupportView.js`：
  - 演示客服名改为“官方客服小星”；
  - 演示欢迎语、客服页 `document.title` 与恢复标题改为“深星空”；
- `src/main/resources/static/css/base.css`：顶部品牌注释改为“深星空 · 全局视觉系统”。

#### Python Agent（单仓内 agent-service）

- `agent-service/app/prompts/system.py`：
  - SYSTEM_V1–V5 与 RESPONDER_PROMPT 中的“你是深星空的 AI 购物助手/客服助手”；
- `agent-service/scripts/test_fabrication_guard.py`：同步更新测试夹具/回复中的品牌文案。

#### 文档与视觉方案

- `PRODUCT.md`：产品名称改为“深星空”；
- `docs/前端架构文档.md`：适用范围品牌名；
- `docs/视觉方案对比/index.html` 及 `src/app.js / shell.html / spec-a~d.html`：
  - 品牌标题/页头/页脚/方案展示中的品牌名；
  - 英文副标 `SHENXINGKONG SELECT`；
  - 方案 B 设计说明改为“品牌名‘深星空’带有星空氛围”；
- `docs/sql/product_search_es.sql`：商品详情回填文案中的品牌名改为“深星空”。

### 2. 数据库数据迁移

新增幂等迁移脚本：

[`docs/sql/brand_rename_to_shenxingkong.sql`](C:/SalesWithAgent/SalesWIthAgent/docs/sql/brand_rename_to_shenxingkong.sql)

覆盖：

- `products`：`name/category/spec/description/detail`；
- `product_search_doc`：`name/category/spec/description/detail`；
- `agent_messages.content`；
- `agent_conversations.title/last_message`。

脚本通过 `REPLACE(..., 旧品牌, '深星空')` 只更新包含旧品牌名的行，可重复执行。

本地 MySQL 已执行，验证：

```text
products.detail 旧品牌 => 0，products.detail 深星空 => 2200
product_search_doc.detail 旧品牌 => 0，深星空 => 2200
agent_messages 旧品牌 => 0
agent_conversations 旧品牌 => 0
```

> 迁移脚本本身必须保留旧品牌字面量作为 `REPLACE`/`WHERE` 的源匹配值；仓库中除该迁移脚本外，已无旧品牌文案。

### 3. 验证

- `node --check src/main/resources/static/js/components/SupportView.js` 通过；
- SupportView Vue 模板在 Node 使用 `vendor/vue.global.prod.js` 编译通过（`TEMPLATE_COMPILE_OK`）；
- `python -m py_compile` 编译 `agent-service/app/prompts/system.py`、`agent-service/scripts/test_fabrication_guard.py` 通过；
- Java 全量测试 **94/94 通过（24 个测试类，0 failure / 0 error）**；
- 本地 MySQL 迁移后旧品牌计数为 0、深星空计数 2200；
- 全仓检索旧品牌/旧英文副标，仅 `docs/sql/brand_rename_to_shenxingkong.sql` 的迁移匹配字面量保留。

### 4. 生效注意

- 前端需清缓存/重启静态资源加载；运行中的 Java 进程若缓存旧静态资源需重启或 devtools 重载；
- Python Agent 若正在运行，需要重启以加载新的系统提示词；
- ES 旧索引（`products_search_v2`）的 `detail` 仍是旧品牌文本；新代码默认索引为 `products_search_v3`，需重启 Java 后重建索引（后台“重建搜索索引”或 `POST /api/admin/products/search/reindex` / `ELASTICSEARCH_SYNC_ON_STARTUP=true`），否则 ES 搜索匹配仍可能使用旧文案；MySQL 降级/商品详情已显示“深星空”。

---

## 四十三、系统稳定性加固（P0/P1/P2，2026-12-24）

> 本清单对应 0/8 稳定性改造，用户明确要求“实现”。本轮未引入新的中间件，基于现有 MySQL/Redis/Kafka/Outbox/Agent 链路补齐故障恢复与一致性闭环。

### 0. 结果总览

| 优先级 | 项目 | 状态 | 核心落地 |
|---|---|---|---|
| P0 | 客服任务异常恢复 | 已完成 | `agent_turn_tasks` + 执行租约 + 定时扫描 + 流式恢复；写阶段恢复先查真实写回执，不盲目重放 |
| P0 | 同一会话并发控制 | 已完成 | 会话行锁 + 活动任务互斥；同会话新消息返回“正在处理”；不同会话并行 |
| P0 | 客服 HITL 唯一确认 | 已完成 | 前端携带 `approvalId`，后端绑定 pending 卡片 `id + action_id`；过期/无卡片文本确认/重复确认均拒绝 |
| P0 | Outbox 租约安全 | 已完成 | `outbox_event.lease_token`；批量续租剩余事件；`markSent/markRetry/markFailed` 条件校验令牌 |
| P1 | 秒杀动态熔断 | 已完成 | Kafka lag + Redis Stream pending 独立探测线程；失败阈值/冷却/恢复次数滞回；关闭新受理入口 |
| P1 | Agent 全链路超时 | 已完成 | Python 在 `resolve_run` 前建立绝对 deadline 并覆盖路由/checkpoint/LLM/工具/最终校验；Java SSE 读取空闲超时 + 兜底落库 |
| P1 | 死信恢复闭环 | 已完成 | `dead_letter_event` 统一登记 Outbox FAILED / Kafka DLT；一致性校验、人工重放、审计、告警、管理端“故障恢复”页 |
| P2 | 语义记忆可靠写入 | 已完成 | `user_memory.vector_*` 状态；Python 内联回调；Java 定时扫描 claim + 指数退避重试 Milvus 向量补齐 |
| P2 | 故障注入与回归测试 | 已完成 | 新增 Java 集成/单元测试与 Python 超时/记忆/写操作回归 |

### 1. 数据库迁移

新增并已在本地 MySQL 执行：[`docs/sql/stability_hardening.sql`](C:/SalesWithAgent/SalesWIthAgent/docs/sql/stability_hardening.sql)

- 新表 `agent_turn_tasks`：任务状态 `PENDING/PROCESSING/SUCCEEDED/FAILED/NEEDS_REVIEW`、租约令牌/到期时间、执行次数、HITL `approval_id/approval_action_id`、`write_started/write_action/write_action_id`、`last_error`；
- `outbox_event` 新增 `lease_token CHAR(36)`；
- `user_memory` 新增 `vector_status`（默认 `PENDING`）、`vector_attempts`、`vector_last_error`、`vector_next_retry_at`、`vector_synced_at` 及重试索引；
- 新表 `dead_letter_event`（`OUTBOX` / `KAFKA_DLT` 统一登记、状态/重放次数/原始 topic 等）；
- 新表 `dead_letter_replay_audit`（重放人、`request_id` 唯一、结果与详情）。

### 2. P0 客服任务恢复 / 同会话并发 / HITL 绑定

涉及文件：
- `Repository/SupportRepository.java`
- `Service/Impl/SupportServiceImpl.java`、`Service/Impl/AgentTurnRecoveryService.java`
- `Service/SupportService.java`、`Controller/SupportController.java`、`DTO/MessageRequest.java`
- `Agent/PythonAgentStream.java`
- 前端 `static/js/components/SupportView.js`

行为：
1. `beginTurn` 在会话行锁内完成：校验幂等键 → 复用已完成回复 → 创建/领取任务 → 插入用户消息；任务与用户消息同一事务提交。
2. 活动任务（`PENDING/PROCESSING`）存在时，同会话新消息直接返回业务异常“当前会话有消息正在处理，请稍后再试”；同幂等键重试返回 pending/已有回复；不同会话不受影响。
3. 任务租约默认 90 秒（`app.support.task.lease-seconds`）；流式执行每 20 秒续租；回复落库时校验租约令牌，旧 worker 被接管后拒绝写回复（fencing）。
4. `AgentTurnRecoveryService` 独立线程池 + 定时扫描超时 PENDING/过期 PROCESSING，重新领取后复用流式 Agent 通道执行；超最大尝试次数落失败兜底文案。
5. 写操作安全：Python `write_executor` 的 `tool_start` 事件新增 `action_id`，`PythonAgentStream` 记录 `write_started`；恢复任务看到写标记时不重跑 Agent，先查 `agent_write_requests` 的真实状态（`SUCCEEDED/IN_PROGRESS/缺失`），写入“需人工核对/未自动重试”回复并置 `NEEDS_REVIEW`，防止退款、取消订单等重复执行。
6. HITL：审批卡片 `extra.approval` 的 pending 状态由后端绑定；`bindApproval` 校验 `approvalId + created_at TTL(900s) + pending + action_id`，在事务内改为 `approved/rejected`，确认消息写入任务；前端 `resolveApproval`/`sendContent` 透传 `approvalId`；无 `approvalId` 的确认文本、过期卡片、已处理卡片重复确认均被拒绝。

### 3. P0 Outbox 租约安全

涉及：`Outbox/OutboxRepository.java`、`Outbox/OutboxRelay.java`、`Outbox/OutboxEvent.java`。

- 每次 `claimBatch` 生成唯一 `lease_token` 写入批量事件；
- `OutboxRelay` 在串行投递的每条事件前对“当前及剩余事件”批量续租，避免 Kafka 慢响应导致后续事件未处理就过期；
- `markSent/markRetry/markFailed` 全部增加 `lease_token = ?` 条件，旧持有者无法改写新持有者状态；租约丢失只记录指标/日志，不重复投递状态；
- 失败进入 DLT 前登记 `dead_letter_event`（来源 `OUTBOX`）。

### 4. P1 秒杀动态熔断

涉及：`Service/SeckillCircuitBreaker.java`、`Mq/SeckillCircuitMonitor.java`、`Mq/SeckillKafkaLagInspector.java`、`Service/Impl/SeckillAdmissionServiceImpl.java`、`VO/SeckillMonitorOverviewVO.java`、`Service/Impl/SeckillMonitorServiceImpl.java`。

- Kafka 模式启动独立单线程 `SeckillCircuitMonitor`（避免阻塞其它 @Scheduled），探测：
  - Kafka consumer group lag（broker/topic 不可达、lag 超阈值）；
  - Redis Stream relay pending 总数（`NOGROUP` 视为 0，Redis 异常视为不健康）；
- 熔断参数：失败阈值 2、冷却 15s、恢复连续成功 2 次、Kafka lag 阈值 1000、Stream pending 阈值 500（全部可通过 `app.seckill.circuit.*` / 环境变量覆盖）；
- 熔断打开时 `SeckillAdmissionService.isAdmissionEnabled()` 返回 false，新提交返回 `SYSTEM_BUSY`；目录展示同步显示暂不可用；已在途资格继续按原链路落单/释放；
- 监控概览增加 `seckillCircuitOpen/Reason/KafkaLag/StreamPending` 字段与熔断告警。

### 5. P1 Agent 全链路超时 + Java SSE 空闲超时

Python：
- `routes/stream.py` 的 `sse_events` 在 `resolve_run/prepare_run` **之前**建立绝对 `deadline`，并用 `asyncio.wait_for(remaining)` 包裹意图路由与 checkpoint 读取；
- 后续 LLM、工具、最终校验共用同一 deadline（主循环在每个心跳/队列等待周期检查并在 finally 取消 pump）；
- `AgentDispatcher.resolve_run` 接收 `deadline` 参数；超时统一记录 `timeout` 指标并输出 error 帧，Java 落兜底。

Java：
- `PythonAgentStream` 增加读取空闲超时（`app.agent.stream.idle-timeout-seconds`，默认 45s；Python 心跳 15s），独立 watchdog 关闭上游 InputStream，随后走现有 `failGracefully` 落兜底回复，保留 tool/progress/ping 透传；
- 同时 `PythonAgentStream` 负责任务租约续期与 fencing 落库。

### 6. P1 死信恢复闭环

- `Repository/FailureEventRepository.java`：统一登记 Outbox FAILED / Kafka DLT，分页查询、状态流转、重放审计；
- `Outbox/KafkaDltAuditListener.java` + `KafkaOutboxConfig.dltAuditKafkaListenerContainerFactory`：消费 `order-events.DLT`、`user-behavior-events.DLT`、`seckill.qualified.dlq.v1` 登记失败事件（独立容器工厂，失败不死循环）；
- `Service/Impl/FailureRecoveryServiceImpl.java`：
  - `list`：按状态/来源分页；
  - `consistency`：按事件类型计算期望消费者集合（`OutboxConsumer` 注册表）与 `consume_log` 对比，附加订单/秒杀资格存在性证据，输出 `CONSISTENT/INCONSISTENT/UNKNOWN` 与详情；
  - `replay`：Outbox FAILED 重置为 NEW；Kafka DLT 重新发布到原始 topic；`request_id` 幂等，全部写 `dead_letter_replay_audit`；已处理/已发送事件不重复重放并标记闭环；
- 管理接口：`GET /api/admin/failures`、`GET /api/admin/failures/{id}/consistency`、`GET /api/admin/failures/{id}/audits`、`POST /api/admin/failures/{id}/replay`；
- 管理端新增“故障恢复”页面（`static/admin/components/failures.js`，菜单/API 已接入）；
- 监控概览 `openFailures` 纳入告警（原有告警历史/飞书链路复用）。

### 7. P2 语义记忆可靠写入

- `user_memory` 向量同步状态机：`PENDING → SYNCING → SYNCED/FAILED`，原子 `claimVectorSync`，`SYNCING` 超过 120s 可回收；
- Python `semantic_memory.write_semantic_memory` 内联 Milvus upsert 成功后回调 Java `/internal/profile/memories/{id}/vector-synced`；失败/回调丢失停留在 PENDING；
- Java `UserMemoryVectorSyncService` 定时扫描（`app.memory.vector-sync.*`，默认每 15s、batch 20）调用 Python `/internal/profile/memory/vector-sync`，按 5/10/20…最高 300s 指数退避重试，成功后标记 `SYNCED`；
- Python 新增 `sync_memory_vector` 幂等补齐函数；`SemanticMemoryClient` 新增 `syncMemoryVector` 客户端；内部接口新增向量同步端点。

### 8. 验证结果

Java 全量测试：

```text
116 tests, 0 failures, 0 errors, 1 skipped
31 test classes
skipped: ProductSearchElasticsearchIntegrationTest（本地未启动 Elasticsearch，Assumptions 跳过）
```

新增/修改回归测试：
- `SupportTaskRecoveryIntegrationTest`（4）：同会话串行/幂等/fencing、过期租约恢复、写阶段不盲目重放且查真实回执、HITL 绑定/过期/重复确认；
- `OutboxLeaseIntegrationTest`（3）：错误令牌不能续租/改状态、claimBatch 发放令牌、FAILED 事件按 eventId 重入队；
- `SeckillCircuitBreakerTest`（3）：失败阈值/恢复滞回、Kafka/Redis pending 探测、熔断关闭受理入口；
- `FailureRecoveryIntegrationTest`（3）：Outbox 失败查询/一致性/重放/审计幂等、已处理失败事件闭环、Kafka DLT 登记与一致性；
- `UserMemoryVectorSyncTest`（1）+ `UserMemoryVectorSyncIntegrationTest`（1）：向量失败退避重试与成功标记、MySQL 状态机；
- `PythonAgentStreamTest`（9）：新增 SSE 上游静默时空闲超时兜底落库；
- Python：`test_budget_timeout.py`（新增 resolve_run 路由/checkpoint 超时与 deadline 透传）、`test_sse.py`、`test_agent_subgraphs.py`、`test_semantic_memory.py`（新增向量重试 helper）、`test_ui_action_writes.py` 均通过；
- 前端静态检查：`SupportView.js`、`admin/components/failures.js`、`admin/api.js`、`admin/app.js` `node --check` 通过；SupportView / AdminFailures 模板 Vue 编译通过。

### 9. 配置与运行注意

- 新增 `application.yaml` 配置：`app.agent.stream.idle-timeout-seconds`、`app.support.approval-ttl-seconds`、`app.support.task.*`、`app.seckill.circuit.*`、`app.memory.vector-sync.*`、`app.kafka.dlt-consumer-group`；
- 本地已执行 `docs/sql/stability_hardening.sql`；其他环境升级前必须执行；
- 测试环境已禁用后台任务恢复/向量同步（`src/test/resources/application.properties`），故障测试直接调用服务方法；
- 当前 Kafka 模式 DLT 审计/重放需要真实 Kafka；in-process 模式下仅支持 Outbox FAILED 查询/重放；
- 写阶段恢复采用“人工核对”安全策略，不自动重做退款/取消订单等写操作；
- 运行中的 Java/Python 服务需要重启以加载新代码；ES live 测试因本地 ES 未运行被跳过，不影响本轮稳定性测试结果。
