-- ============================================================
-- 阶段 0：交易一致性加固（幂等迁移，可重复执行）
--
-- 用法（命令行指定库即可）：
--   mysql -h 127.0.0.1 -u root -p saleswithagent < docs/sql/stage0_hardening.sql
--
-- 说明：
--   MySQL 8 不支持 ADD COLUMN IF NOT EXISTS，这里用 information_schema
--   判断 + 动态 SQL，重复执行只会打印“已存在”，不会报 Duplicate column。
-- ============================================================

USE saleswithagent;

SELECT DATABASE() AS current_db, @@hostname AS host, @@port AS port;

-- 1) orders.stock_deducted
SET @exists := (SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE()
                  AND table_name = 'orders'
                  AND column_name = 'stock_deducted');
SET @ddl := IF(@exists = 0,
  'ALTER TABLE orders ADD COLUMN stock_deducted TINYINT NOT NULL DEFAULT 0 COMMENT ''库存是否已扣减：1=已扣，0=历史单未扣'' AFTER user_coupon_id',
  'SELECT ''orders.stock_deducted 已存在，跳过'' AS skip_msg');
PREPARE stage0_stmt FROM @ddl;
EXECUTE stage0_stmt;
DEALLOCATE PREPARE stage0_stmt;

-- 2) orders.idempotency_key
SET @exists := (SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE()
                  AND table_name = 'orders'
                  AND column_name = 'idempotency_key');
SET @ddl := IF(@exists = 0,
  'ALTER TABLE orders ADD COLUMN idempotency_key VARCHAR(64) NULL COMMENT ''下单幂等键：同一用户同一键只生成一张订单'' AFTER stock_deducted',
  'SELECT ''orders.idempotency_key 已存在，跳过'' AS skip_msg');
PREPARE stage0_stmt FROM @ddl;
EXECUTE stage0_stmt;
DEALLOCATE PREPARE stage0_stmt;

-- 3) orders 幂等唯一键 (user_id, idempotency_key)
SET @exists := (SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE()
                  AND table_name = 'orders'
                  AND index_name = 'uk_orders_idempotency');
SET @ddl := IF(@exists = 0,
  'ALTER TABLE orders ADD UNIQUE KEY uk_orders_idempotency (user_id, idempotency_key)',
  'SELECT ''uk_orders_idempotency 已存在，跳过'' AS skip_msg');
PREPARE stage0_stmt FROM @ddl;
EXECUTE stage0_stmt;
DEALLOCATE PREPARE stage0_stmt;

-- 4) user_coupons 按订单号回查/退回
SET @exists := (SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE()
                  AND table_name = 'user_coupons'
                  AND index_name = 'idx_user_coupons_order_no');
SET @ddl := IF(@exists = 0,
  'ALTER TABLE user_coupons ADD KEY idx_user_coupons_order_no (order_no)',
  'SELECT ''idx_user_coupons_order_no 已存在，跳过'' AS skip_msg');
PREPARE stage0_stmt FROM @ddl;
EXECUTE stage0_stmt;
DEALLOCATE PREPARE stage0_stmt;

-- 5) 结果自检：必须输出 STAGE0_SCHEMA_OK
SELECT IF(
  (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema = DATABASE() AND table_name = 'orders'
       AND column_name IN ('stock_deducted', 'idempotency_key')) = 2
  AND (SELECT COUNT(*) FROM information_schema.statistics
     WHERE table_schema = DATABASE() AND table_name = 'orders'
       AND index_name = 'uk_orders_idempotency') >= 1
  AND (SELECT COUNT(*) FROM information_schema.statistics
     WHERE table_schema = DATABASE() AND table_name = 'user_coupons'
       AND index_name = 'idx_user_coupons_order_no') >= 1,
  'STAGE0_SCHEMA_OK', 'STAGE0_SCHEMA_INCOMPLETE') AS result;

-- 6) 字段明细（人工核对）
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
FROM information_schema.columns
WHERE table_schema = DATABASE() AND table_name = 'orders'
  AND column_name IN ('stock_deducted', 'idempotency_key')
ORDER BY ORDINAL_POSITION;
