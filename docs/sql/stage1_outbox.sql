-- ============================================================
-- 阶段 1：Outbox + 消费者（幂等，可重复执行）
--
-- 设计说明：
--   本阶段不引入外部 MQ，先用 MySQL 的 outbox_event 作为可靠事件表，
--   由应用内的 OutboxRelay 轮询、按消费者分发；后续接 RocketMQ/Kafka 时
--   只需把 relay 的“分发”换成 publish，消费者侧接 listener 即可。
--
-- 用法：
--   mysql -h 127.0.0.1 -u root -p saleswithagent < docs/sql/stage1_outbox.sql
-- ============================================================

USE saleswithagent;

SELECT DATABASE() AS current_db, @@hostname AS host, @@port AS port;

-- 1) Outbox 事件表：与业务表同库，保证“事实 + 待发事件”同一事务
CREATE TABLE IF NOT EXISTS outbox_event (
    id             BIGINT NOT NULL AUTO_INCREMENT,
    event_id       CHAR(36) NOT NULL COMMENT '事件唯一 id，消费者幂等键',
    aggregate_type VARCHAR(32) NOT NULL COMMENT '聚合类型：ORDER',
    aggregate_id   VARCHAR(64) NOT NULL COMMENT '聚合 id：订单号',
    event_type     VARCHAR(64) NOT NULL COMMENT 'order.created / order.canceled',
    payload        JSON NOT NULL COMMENT '事件体',
    status         TINYINT NOT NULL DEFAULT 0 COMMENT '0 NEW / 1 PROCESSING / 2 SENT / 3 FAILED',
    retry_count    INT NOT NULL DEFAULT 0,
    next_retry_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    locked_until   DATETIME NULL COMMENT '领取后的租约到期时间，防多实例重复领取',
    last_error     VARCHAR(512) NULL,
    trace_id       VARCHAR(64) NULL,
    created_at     DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    published_at   DATETIME NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_outbox_event_id (event_id),
    KEY idx_outbox_poll (status, next_retry_at),
    KEY idx_outbox_aggregate (aggregate_type, aggregate_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Outbox 可靠事件表';

-- 2) 消费幂等表：每个消费者对同一 event_id 只处理一次
CREATE TABLE IF NOT EXISTS consume_log (
    event_id      CHAR(36) NOT NULL,
    consumer_name VARCHAR(64) NOT NULL,
    consumed_at   DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (event_id, consumer_name),
    KEY idx_consume_time (consumed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='消费者幂等记录';

-- 3) 通知：订单提交/取消的站内信（后续可换成短信/推送，写入方式不变）
CREATE TABLE IF NOT EXISTS user_notifications (
    id         BIGINT NOT NULL AUTO_INCREMENT,
    user_id    BIGINT NOT NULL,
    type       VARCHAR(32) NOT NULL COMMENT 'ORDER_CREATED / ORDER_CANCELED',
    title      VARCHAR(128) NOT NULL,
    content    VARCHAR(512) NOT NULL,
    order_no   VARCHAR(32) NULL,
    event_id   CHAR(36) NOT NULL,
    read_flag  TINYINT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_notify_event (event_id),
    KEY idx_notify_user (user_id, read_flag, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用户通知';

-- 4) 搜索索引投影：当前用 DB 表模拟索引文档，接 ES 后替换消费者实现即可
CREATE TABLE IF NOT EXISTS product_search_doc (
    product_id BIGINT NOT NULL,
    name       VARCHAR(100) NOT NULL,
    category   VARCHAR(20) NOT NULL,
    price      DECIMAL(10,2) NOT NULL,
    sales      INT NOT NULL,
    stock      INT NOT NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (product_id),
    KEY idx_search_category (category)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='商品搜索索引投影';

-- 5) AI 上下文缓存：订单事件后预计算用户最近订单摘要，客服聊天直接读缓存
CREATE TABLE IF NOT EXISTS agent_user_context (
    user_id     BIGINT NOT NULL,
    context_json JSON NOT NULL,
    updated_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Agent 用户上下文缓存';

-- 6) 自检
SELECT IF(
    (SELECT COUNT(*) FROM information_schema.tables
       WHERE table_schema = DATABASE()
         AND table_name IN ('outbox_event','consume_log','user_notifications','product_search_doc','agent_user_context')) = 5,
    'STAGE1_SCHEMA_OK', 'STAGE1_SCHEMA_INCOMPLETE') AS result;

SELECT table_name, table_rows
FROM information_schema.tables
WHERE table_schema = DATABASE()
  AND table_name IN ('outbox_event','consume_log','user_notifications','product_search_doc','agent_user_context')
ORDER BY table_name;
