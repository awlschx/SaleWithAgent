-- ============================================================
-- 订单售后服务域（v1：仅退款 / 退货退款，普通订单）
--
-- 用法：
--   mysql -h 127.0.0.1 -u root -p saleswithagent < docs/sql/after_sale.sql
--
-- 说明：
--   - 幂等建表（CREATE TABLE IF NOT EXISTS），可重复执行；
--   - 状态机：PENDING_REVIEW / APPROVED / RETURNING / COMPLETED / REJECTED / CANCELLED；
--   - idempotency_key 唯一约束 (user_id, idempotency_key)，同一用户同一键只落一张售后单；
--   - 所有金额/时间均由服务端生成，不自客户端接收。
-- ============================================================

USE saleswithagent;

CREATE TABLE IF NOT EXISTS after_sale_tickets (
  id BIGINT NOT NULL AUTO_INCREMENT,
  ticket_no VARCHAR(32) NOT NULL COMMENT '售后单号：AS + 时间戳 + 随机数',
  user_id BIGINT NOT NULL COMMENT '下单用户',
  order_no VARCHAR(32) NOT NULL COMMENT '订单号',
  after_sale_type VARCHAR(20) NOT NULL COMMENT 'REFUND_ONLY / RETURN_REFUND',
  status VARCHAR(24) NOT NULL COMMENT 'PENDING_REVIEW/APPROVED/RETURNING/COMPLETED/REJECTED/CANCELLED',
  reason_code VARCHAR(32) NULL,
  reason_text VARCHAR(500) NULL,
  self_reported_facts JSON NULL COMMENT '用户自述事实（未核验）',
  apply_amount DECIMAL(12,2) NOT NULL COMMENT '申请退款金额（服务端计算）',
  refund_amount DECIMAL(12,2) NULL COMMENT '模拟退款金额',
  policy_version VARCHAR(32) NOT NULL COMMENT '资格规则版本',
  idempotency_key VARCHAR(64) NOT NULL,
  return_company VARCHAR(64) NULL,
  return_tracking_no VARCHAR(64) NULL,
  returned_at DATETIME NULL COMMENT '用户提交回寄物流的时间',
  review_remark VARCHAR(500) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  reviewed_at DATETIME NULL,
  refunded_at DATETIME NULL,
  closed_at DATETIME NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_after_sale_ticket_no (ticket_no),
  UNIQUE KEY uk_after_sale_idempotency (user_id, idempotency_key),
  KEY idx_after_sale_user_status (user_id, status, created_at),
  KEY idx_after_sale_order_status (order_no, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='售后主单';

CREATE TABLE IF NOT EXISTS after_sale_items (
  id BIGINT NOT NULL AUTO_INCREMENT,
  ticket_id BIGINT NOT NULL,
  order_item_id BIGINT NOT NULL COMMENT 'order_items.id',
  product_id BIGINT NOT NULL,
  product_name VARCHAR(256) NOT NULL,
  spec VARCHAR(64) NULL,
  price DECIMAL(10,2) NOT NULL,
  quantity INT NOT NULL,
  refund_amount DECIMAL(12,2) NOT NULL DEFAULT 0.00,
  PRIMARY KEY (id),
  KEY idx_after_sale_items_ticket (ticket_id),
  KEY idx_after_sale_items_order_item (order_item_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='售后明细';

CREATE TABLE IF NOT EXISTS after_sale_logs (
  id BIGINT NOT NULL AUTO_INCREMENT,
  ticket_id BIGINT NOT NULL,
  action VARCHAR(32) NOT NULL,
  from_status VARCHAR(24) NULL,
  to_status VARCHAR(24) NULL,
  operator_type VARCHAR(16) NOT NULL COMMENT 'USER / ADMIN / SYSTEM',
  operator_id VARCHAR(64) NULL,
  remark VARCHAR(500) NULL,
  trace_id VARCHAR(64) NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  KEY idx_after_sale_logs_ticket (ticket_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='售后状态流转审计';

-- 自检：三张表都必须存在，输出 AFTER_SALE_SCHEMA_OK
SELECT IF(
  (SELECT COUNT(*) FROM information_schema.tables
     WHERE table_schema = DATABASE()
       AND table_name IN ('after_sale_tickets', 'after_sale_items', 'after_sale_logs')) = 3,
  'AFTER_SALE_SCHEMA_OK', 'AFTER_SALE_SCHEMA_INCOMPLETE') AS result;
