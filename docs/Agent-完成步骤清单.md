# Agent 完成步骤清单

> 更新时间：2026-12-15
> 当前阶段：**阶段 0（交易一致性）+ 销量口径 + 阶段 1（Outbox + 消费者）+ 阶段 1.5（Kafka 接入）+ traceId 全链路** 已完成；阶段 2（服务拆分 / RocketMQ / CDC）未开始；Repository 层重复代码提取已完成（见第八节）。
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
5. **支付/超时取消**：延迟消息 + `payment.timeout` 事件，订单状态增加「待付款」；销量计入时点随支付成功迁移。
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
