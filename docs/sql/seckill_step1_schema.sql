-- ============================================================
-- 秒杀 Step 1：建表 + 订单“待支付”/支付回调前置（幂等，可重复执行）
--
-- 用法（命令行指定库即可）：
--   mysql -h 127.0.0.1 -u root -p saleswithagent < docs/sql/seckill_step1_schema.sql
--
-- 说明：
--   1. 新建 6 张秒杀表：活动、活动商品、资格、库存台账、管理审计、对账差异；
--   2. orders 增加订单类型、资格关联、支付截止/支付时间、支付流水号；
--   3. 全部 DDL 幂等，重复执行只打印“已存在，跳过”；正常输出 SECKILL_STEP1_SCHEMA_OK。
-- ============================================================

USE saleswithagent;

SELECT DATABASE() AS current_db, @@hostname AS host, @@port AS port;

-- ------------------------------------------------------------
-- 一、orders 表增量字段（支持“待支付”与支付回调幂等）
-- ------------------------------------------------------------

-- 1) orders.order_type：0=普通订单，1=秒杀订单
SET @exists := (SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE()
                  AND table_name = 'orders'
                  AND column_name = 'order_type');
SET @ddl := IF(@exists = 0,
  'ALTER TABLE orders ADD COLUMN order_type TINYINT NOT NULL DEFAULT 0 COMMENT ''订单类型：0=普通订单，1=秒杀订单'' AFTER status',
  'SELECT ''orders.order_type 已存在，跳过'' AS skip_msg');
PREPARE seckill_step1_stmt FROM @ddl;
EXECUTE seckill_step1_stmt;
DEALLOCATE PREPARE seckill_step1_stmt;

-- 2) orders.seckill_qualification_id：秒杀资格 id，普通订单为 NULL
SET @exists := (SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE()
                  AND table_name = 'orders'
                  AND column_name = 'seckill_qualification_id');
SET @ddl := IF(@exists = 0,
  'ALTER TABLE orders ADD COLUMN seckill_qualification_id CHAR(36) NULL COMMENT ''秒杀资格 id（0/1/4 状态资格唯一对应秒杀单）'' AFTER order_type',
  'SELECT ''orders.seckill_qualification_id 已存在，跳过'' AS skip_msg');
PREPARE seckill_step1_stmt FROM @ddl;
EXECUTE seckill_step1_stmt;
DEALLOCATE PREPARE seckill_step1_stmt;

-- 3) orders.pay_expire_at：待支付截止时间（落单后 15 分钟）
SET @exists := (SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE()
                  AND table_name = 'orders'
                  AND column_name = 'pay_expire_at');
SET @ddl := IF(@exists = 0,
  'ALTER TABLE orders ADD COLUMN pay_expire_at DATETIME(3) NULL COMMENT ''支付截止时间：待支付单超过此时间关闭'' AFTER seckill_qualification_id',
  'SELECT ''orders.pay_expire_at 已存在，跳过'' AS skip_msg');
PREPARE seckill_step1_stmt FROM @ddl;
EXECUTE seckill_step1_stmt;
DEALLOCATE PREPARE seckill_step1_stmt;

-- 4) orders.paid_at：支付成功时间（幂等判断）
SET @exists := (SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE()
                  AND table_name = 'orders'
                  AND column_name = 'paid_at');
SET @ddl := IF(@exists = 0,
  'ALTER TABLE orders ADD COLUMN paid_at DATETIME(3) NULL COMMENT ''支付成功时间（支付回调幂等判断）'' AFTER pay_expire_at',
  'SELECT ''orders.paid_at 已存在，跳过'' AS skip_msg');
PREPARE seckill_step1_stmt FROM @ddl;
EXECUTE seckill_step1_stmt;
DEALLOCATE PREPARE seckill_step1_stmt;

-- 5) orders.payment_no：支付流水号（支付回调幂等/对账；唯一索引兜底）
SET @exists := (SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE()
                  AND table_name = 'orders'
                  AND column_name = 'payment_no');
SET @ddl := IF(@exists = 0,
  'ALTER TABLE orders ADD COLUMN payment_no VARCHAR(64) NULL COMMENT ''支付流水号：支付回调幂等与对账'' AFTER paid_at',
  'SELECT ''orders.payment_no 已存在，跳过'' AS skip_msg');
PREPARE seckill_step1_stmt FROM @ddl;
EXECUTE seckill_step1_stmt;
DEALLOCATE PREPARE seckill_step1_stmt;

-- 6) 唯一索引：一张秒杀资格最多落一张订单
SET @exists := (SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE()
                  AND table_name = 'orders'
                  AND index_name = 'uk_orders_seckill_qualification');
SET @ddl := IF(@exists = 0,
  'ALTER TABLE orders ADD UNIQUE KEY uk_orders_seckill_qualification (seckill_qualification_id)',
  'SELECT ''uk_orders_seckill_qualification 已存在，跳过'' AS skip_msg');
PREPARE seckill_step1_stmt FROM @ddl;
EXECUTE seckill_step1_stmt;
DEALLOCATE PREPARE seckill_step1_stmt;

-- 7) 唯一索引：支付流水号只能入账一次（NULL 不参与唯一冲突）
SET @exists := (SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE()
                  AND table_name = 'orders'
                  AND index_name = 'uk_orders_payment_no');
SET @ddl := IF(@exists = 0,
  'ALTER TABLE orders ADD UNIQUE KEY uk_orders_payment_no (payment_no)',
  'SELECT ''uk_orders_payment_no 已存在，跳过'' AS skip_msg');
PREPARE seckill_step1_stmt FROM @ddl;
EXECUTE seckill_step1_stmt;
DEALLOCATE PREPARE seckill_step1_stmt;

-- 8) 超时关单扫描索引：order_type + status + pay_expire_at
SET @exists := (SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE()
                  AND table_name = 'orders'
                  AND index_name = 'idx_orders_seckill_timeout');
SET @ddl := IF(@exists = 0,
  'ALTER TABLE orders ADD KEY idx_orders_seckill_timeout (order_type, status, pay_expire_at)',
  'SELECT ''idx_orders_seckill_timeout 已存在，跳过'' AS skip_msg');
PREPARE seckill_step1_stmt FROM @ddl;
EXECUTE seckill_step1_stmt;
DEALLOCATE PREPARE seckill_step1_stmt;

-- ------------------------------------------------------------
-- 二、秒杀领域新表
-- ------------------------------------------------------------

-- 1) 秒杀活动
CREATE TABLE IF NOT EXISTS seckill_activity (
    id             BIGINT NOT NULL AUTO_INCREMENT,
    name           VARCHAR(64) NOT NULL COMMENT '活动名称',
    start_at       DATETIME(3) NOT NULL COMMENT '开始时间',
    end_at         DATETIME(3) NOT NULL COMMENT '结束时间',
    status         TINYINT NOT NULL DEFAULT 0 COMMENT '0=未开始，1=进行中，2=已结束',
    frozen         TINYINT NOT NULL DEFAULT 0 COMMENT '0=正常，1=冻结（只停新提交）',
    created_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_seckill_activity_window (status, start_at),
    KEY idx_seckill_activity_end (status, end_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='秒杀活动';

-- 2) 活动商品（库存单元）
CREATE TABLE IF NOT EXISTS seckill_activity_product (
    id             BIGINT NOT NULL AUTO_INCREMENT,
    activity_id    BIGINT NOT NULL COMMENT '活动 id',
    product_id     BIGINT NOT NULL COMMENT '商品 id',
    seckill_price  DECIMAL(10,2) NOT NULL COMMENT '秒杀价',
    carve_stock    INT NOT NULL DEFAULT 0 COMMENT '当前活动划出净额：可抢+在途+待支付+已支付未退',
    per_user_limit INT NOT NULL DEFAULT 1 COMMENT '同一用户在该活动商品的限购单数',
    version        INT NOT NULL DEFAULT 0 COMMENT '乐观锁版本',
    created_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_seckill_activity_product (activity_id, product_id),
    KEY idx_seckill_ap_product (product_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='秒杀活动商品（库存单元）';

-- 3) 秒杀资格（每次尝试一条；status 0/1/4 占住“有效资格”唯一位）
CREATE TABLE IF NOT EXISTS seckill_qualification (
    qualification_id CHAR(36) NOT NULL COMMENT '资格 id（同时作为 Stream/Kafka 幂等键）',
    activity_id      BIGINT NOT NULL,
    product_id       BIGINT NOT NULL,
    user_id          BIGINT NOT NULL,
    status           TINYINT NOT NULL DEFAULT 0 COMMENT '0=处理中，1=已成单，2=失败，3=已释放，4=已退款（不恢复资格）',
    reason_code      VARCHAR(32) NULL COMMENT '失败/释放原因：SYSTEM_BUSY / ACTIVITY_ENDED / PAY_TIMEOUT / USER_CANCEL / ACTIVITY_END',
    order_no         VARCHAR(32) NULL COMMENT '已落订单号',
    version          INT NOT NULL DEFAULT 0,
    created_at       DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at       DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    active_flag      TINYINT GENERATED ALWAYS AS (
                         CASE WHEN status IN (0, 1, 4) THEN 1 ELSE NULL END
                     ) STORED COMMENT '有效资格占位：同一活动商品同一用户最多一个',
    PRIMARY KEY (qualification_id),
    UNIQUE KEY uk_seckill_qualification_active (activity_id, product_id, user_id, active_flag),
    KEY idx_seckill_qualification_user (user_id, activity_id, product_id, created_at),
    KEY idx_seckill_qualification_order (order_no),
    KEY idx_seckill_qualification_status (status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='秒杀资格/尝试记录';

-- 4) 库存台账（append-only；idem_key 保证释放、划出、退款只记一次）
CREATE TABLE IF NOT EXISTS seckill_stock_ledger (
    id             BIGINT NOT NULL AUTO_INCREMENT,
    activity_id    BIGINT NOT NULL,
    product_id     BIGINT NOT NULL,
    qualification_id CHAR(36) NULL,
    biz_type       VARCHAR(32) NOT NULL COMMENT 'CARVE_IN/CARVE_OUT/RESERVE/RELEASE_POOL/RELEASE_PRODUCT/ACTIVITY_END_RETURN/REFUND_RETURN',
    product_delta  INT NOT NULL DEFAULT 0 COMMENT '对 products.stock 的有符号影响',
    carve_delta    INT NOT NULL DEFAULT 0 COMMENT '对 carve_stock 的有符号影响',
    idem_key       VARCHAR(96) NOT NULL COMMENT '幂等键：QUAL:<id>:RESERVE / QUAL:<id>:RELEASE / REFUND:<orderNo> / CARVE:<opId>',
    operator_id    BIGINT NULL COMMENT '管理操作人；系统事件为 NULL',
    remark         VARCHAR(255) NULL,
    created_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_seckill_ledger_idem (idem_key),
    KEY idx_seckill_ledger_ap_time (activity_id, product_id, created_at),
    KEY idx_seckill_ledger_qualification (qualification_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='秒杀库存台账';

-- 5) 管理操作审计（创建活动、调整库存、冻结/解冻）
CREATE TABLE IF NOT EXISTS seckill_admin_audit (
    id          BIGINT NOT NULL AUTO_INCREMENT,
    activity_id BIGINT NOT NULL,
    action      VARCHAR(32) NOT NULL COMMENT 'CREATE / ADJUST_IN / ADJUST_OUT / FREEZE / UNFREEZE',
    operator_id BIGINT NOT NULL,
    request_id  VARCHAR(64) NOT NULL COMMENT '操作幂等号',
    payload     JSON NULL,
    created_at  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_seckill_admin_request (request_id),
    KEY idx_seckill_admin_activity (activity_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='秒杀管理操作审计';

-- 6) 对账差异证据（发现差异后冻结活动并等人工处理）
CREATE TABLE IF NOT EXISTS seckill_reconcile_diff (
    id            BIGINT NOT NULL AUTO_INCREMENT,
    activity_id   BIGINT NOT NULL,
    product_id    BIGINT NOT NULL,
    diff_type     VARCHAR(64) NOT NULL,
    expected_json JSON NULL,
    actual_json   JSON NULL,
    status        VARCHAR(16) NOT NULL DEFAULT 'OPEN' COMMENT 'OPEN / FIXED',
    created_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    resolved_by   BIGINT NULL,
    resolved_at   DATETIME(3) NULL,
    PRIMARY KEY (id),
    KEY idx_seckill_diff_status (activity_id, product_id, status),
    KEY idx_seckill_diff_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='秒杀对账差异';

-- ------------------------------------------------------------
-- 三、自检
-- ------------------------------------------------------------
SELECT IF(
    (SELECT COUNT(*) FROM information_schema.tables
       WHERE table_schema = DATABASE()
         AND table_name IN ('seckill_activity', 'seckill_activity_product', 'seckill_qualification',
                            'seckill_stock_ledger', 'seckill_admin_audit', 'seckill_reconcile_diff')) = 6
    AND (SELECT COUNT(*) FROM information_schema.columns
       WHERE table_schema = DATABASE()
         AND table_name = 'orders'
         AND column_name IN ('order_type', 'seckill_qualification_id', 'pay_expire_at', 'paid_at', 'payment_no')) = 5
    AND (SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics
       WHERE table_schema = DATABASE()
         AND table_name = 'orders'
         AND index_name IN ('uk_orders_seckill_qualification', 'uk_orders_payment_no', 'idx_orders_seckill_timeout')) = 3,
    'SECKILL_STEP1_SCHEMA_OK', 'SECKILL_STEP1_SCHEMA_INCOMPLETE') AS result;

SELECT table_name, table_rows
FROM information_schema.tables
WHERE table_schema = DATABASE()
  AND table_name IN ('seckill_activity', 'seckill_activity_product', 'seckill_qualification',
                     'seckill_stock_ledger', 'seckill_admin_audit', 'seckill_reconcile_diff')
ORDER BY table_name;

SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
FROM information_schema.columns
WHERE table_schema = DATABASE() AND table_name = 'orders'
  AND column_name IN ('order_type', 'seckill_qualification_id', 'pay_expire_at', 'paid_at', 'payment_no')
ORDER BY ORDINAL_POSITION;
