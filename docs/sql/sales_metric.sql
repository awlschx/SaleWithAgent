-- ============================================================
-- 销量口径迁移（幂等，可重复执行）
--
-- 口径：商品销量 = 有效订单中的商品件数（SUM(quantity)）
--   - 当前系统没有支付环节，订单创建即「待发货」，视为支付成功 → 下单时计入
--   - 取消订单回退；已完成订单不回退；退款流程暂未实现
--   - 只统计商品件数，不统计订单数/金额
--   - 存量订单 sales_counted=0：上线切面之前的订单不回填，避免与种子销量重复计数
--
-- 用法：
--   mysql -h 127.0.0.1 -u root -p saleswithagent < docs/sql/sales_metric.sql
--
-- 前置：docs/sql/stage0_hardening.sql 已执行
-- ============================================================

USE saleswithagent;

SELECT DATABASE() AS current_db, @@hostname AS host, @@port AS port;

-- 1) orders.sales_counted
SET @exists := (SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE()
                  AND table_name = 'orders'
                  AND column_name = 'sales_counted');
SET @ddl := IF(@exists = 0,
  'ALTER TABLE orders ADD COLUMN sales_counted TINYINT NOT NULL DEFAULT 0 COMMENT ''销量是否已计入：1=已计入，0=历史单未计入''',
  'SELECT ''orders.sales_counted 已存在，跳过'' AS skip_msg');
PREPARE sales_stmt FROM @ddl;
EXECUTE sales_stmt;
DEALLOCATE PREPARE sales_stmt;

-- 2) 结果自检：必须输出 SALES_SCHEMA_OK
SELECT IF(
  (SELECT COUNT(*) FROM information_schema.columns
     WHERE table_schema = DATABASE() AND table_name = 'orders'
       AND column_name = 'sales_counted') = 1,
  'SALES_SCHEMA_OK', 'SALES_SCHEMA_INCOMPLETE') AS result;

-- 3) 字段明细（人工核对）
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
FROM information_schema.columns
WHERE table_schema = DATABASE() AND table_name = 'orders'
  AND column_name = 'sales_counted';

-- 4) 切面现状：存量订单默认 0，新订单由应用写入 1
SELECT sales_counted, COUNT(*) AS order_count
FROM orders
GROUP BY sales_counted;
