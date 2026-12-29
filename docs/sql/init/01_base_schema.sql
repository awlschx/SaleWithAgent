-- ============================================================
-- 深星空（SalesWithAgent）商城基础表结构（空库初始化第 1 步）
--
-- 说明：
--   1. 本文件仅包含此前未在 docs/sql/ 中单独建表的 14 张基础表；
--   2. 故意不包含后续增量迁移新增的列/索引（由 manifest.txt 顺序执行
--      stage0_hardening.sql / sales_metric.sql / product_search_es.sql /
--      seckill_step1_schema.sql 等幂等脚本补齐），确保迁移链真实可验证；
--   3. 不写死 USE <db>，请通过 scripts/init-db.ps1 或 init-db.sh 指定目标库；
--   4. 全部使用 CREATE TABLE IF NOT EXISTS，可安全重复执行。
-- ============================================================

-- 1) 用户表
CREATE TABLE IF NOT EXISTS users (
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    phone      VARCHAR(20)  NOT NULL COMMENT '登录手机号（唯一）',
    password   VARCHAR(255) NOT NULL COMMENT 'BCrypt 密码哈希',
    nickname   VARCHAR(64)  NOT NULL COMMENT '用户昵称',
    avatar     VARCHAR(255) NULL     COMMENT '头像地址（可选）',
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_users_phone (phone)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商城用户';

-- 2) 商品主表（description / detail 由 product_search_es.sql 增量补齐）
CREATE TABLE IF NOT EXISTS products (
    id             BIGINT        NOT NULL AUTO_INCREMENT,
    name           VARCHAR(100)  NOT NULL COMMENT '商品名称',
    spec           VARCHAR(50)   NOT NULL DEFAULT '默认' COMMENT '单规格名称',
    category       VARCHAR(20)   NOT NULL COMMENT '商品类目',
    price          DECIMAL(10,2) NOT NULL COMMENT '售价',
    original_price DECIMAL(10,2) NULL     COMMENT '划线原价',
    sales          INT           NOT NULL DEFAULT 0 COMMENT '累计销量（有效订单件数）',
    stock          INT           NOT NULL DEFAULT 0 COMMENT '可用库存',
    hue            INT           NOT NULL DEFAULT 0 COMMENT '前端占位图色相 0~360',
    avatar         VARCHAR(255)  NULL     COMMENT '商品主图/图标地址',
    flash_price    DECIMAL(10,2) NULL     COMMENT '旧版商品秒杀价（非空且 >0 表示参与）',
    flash_percent  INT           NOT NULL DEFAULT 0 COMMENT '旧版秒杀进度百分比',
    flash_stock    INT           NOT NULL DEFAULT 0 COMMENT '旧版秒杀库存',
    flash_start_at DATETIME      NULL     COMMENT '旧版秒杀开始时间',
    flash_end_at   DATETIME      NULL     COMMENT '旧版秒杀结束时间',
    created_at     DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at     DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_category (category),
    KEY idx_flash_time (flash_start_at, flash_end_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商品主数据';

-- 3) 首页轮播图
CREATE TABLE IF NOT EXISTS banners (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    title       VARCHAR(100) NOT NULL COMMENT '主标题',
    description VARCHAR(255) NULL     COMMENT '副标题/描述',
    button_text VARCHAR(50)  NULL     COMMENT '按钮文案',
    bg_color    VARCHAR(32)  NULL     COMMENT '背景色',
    link_type   VARCHAR(32)  NULL     COMMENT '跳转类型',
    link_target VARCHAR(255) NULL     COMMENT '跳转目标',
    sort        INT          NOT NULL DEFAULT 0 COMMENT '排序（升序）',
    enabled     TINYINT      NOT NULL DEFAULT 1 COMMENT '1=启用，0=停用',
    start_at    DATETIME     NULL     COMMENT '生效开始时间（NULL 表示不限）',
    end_at      DATETIME     NULL     COMMENT '生效结束时间（NULL 表示不限）',
    image       VARCHAR(255) NULL     COMMENT '轮播图地址',
    created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_banners_enabled_sort (enabled, sort, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='首页轮播图';

-- 4) 收货地址
CREATE TABLE IF NOT EXISTS addresses (
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    user_id    BIGINT       NOT NULL COMMENT '所属用户 id',
    name       VARCHAR(64)  NOT NULL COMMENT '收货人姓名',
    phone      VARCHAR(20)  NOT NULL COMMENT '收货人手机号',
    region     VARCHAR(128) NOT NULL COMMENT '省市区',
    detail     VARCHAR(255) NOT NULL COMMENT '详细地址',
    is_default TINYINT      NOT NULL DEFAULT 0 COMMENT '1=默认地址，0=普通地址',
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_addresses_user (user_id, is_default, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户收货地址';

-- 5) 购物车
CREATE TABLE IF NOT EXISTS cart_items (
    id         BIGINT      NOT NULL AUTO_INCREMENT,
    user_id    BIGINT      NOT NULL,
    product_id BIGINT      NOT NULL,
    spec       VARCHAR(50) NOT NULL DEFAULT '默认',
    quantity   INT         NOT NULL DEFAULT 1,
    selected   TINYINT     NOT NULL DEFAULT 1 COMMENT '1=勾选结算，0=未勾选',
    created_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_cart_user_product_spec (user_id, product_id, spec),
    KEY idx_cart_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='购物车明细';

-- 6) 商品收藏
CREATE TABLE IF NOT EXISTS favorites (
    id         BIGINT   NOT NULL AUTO_INCREMENT,
    user_id    BIGINT   NOT NULL,
    product_id BIGINT   NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_favorites_user_product (user_id, product_id),
    KEY idx_favorites_user (user_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户收藏';

-- 7) 优惠券模板
CREATE TABLE IF NOT EXISTS coupon_templates (
    id            BIGINT        NOT NULL AUTO_INCREMENT,
    title         VARCHAR(100)  NOT NULL COMMENT '优惠券标题',
    min_amount    DECIMAL(10,2) NOT NULL DEFAULT 0.00 COMMENT '使用门槛金额',
    off_amount    DECIMAL(10,2) NOT NULL COMMENT '满减金额',
    category      VARCHAR(32)   NULL     COMMENT '适用类目（NULL 或空表示全场通用）',
    valid_days    INT           NOT NULL DEFAULT 7 COMMENT '领取后有效天数',
    total_stock   INT           NOT NULL DEFAULT 0 COMMENT '发放总库存',
    claimed_count INT           NOT NULL DEFAULT 0 COMMENT '已领取数量',
    status        TINYINT       NOT NULL DEFAULT 1 COMMENT '1=上架，0=下架',
    created_at    DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_coupon_templates_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='优惠券模板';

-- 8) 用户优惠券（idx_user_coupons_order_no 由 stage0_hardening.sql 补齐）
CREATE TABLE IF NOT EXISTS user_coupons (
    id          BIGINT      NOT NULL AUTO_INCREMENT,
    user_id     BIGINT      NOT NULL,
    template_id BIGINT      NOT NULL,
    used        TINYINT     NOT NULL DEFAULT 0 COMMENT '0=未使用，1=已核销',
    used_at     DATETIME    NULL     COMMENT '核销时间',
    order_no    VARCHAR(32) NULL     COMMENT '核销订单号',
    expire_at   DATETIME    NOT NULL COMMENT '过期时间',
    created_at  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_coupon_template (user_id, template_id),
    KEY idx_user_coupons_user (user_id, used, expire_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户领取的优惠券';

-- 9) 订单主表（增量列 stock_deducted / idempotency_key / sales_counted /
--    order_type / seckill_qualification_id / pay_expire_at / paid_at / payment_no
--    分别由 stage0_hardening.sql / sales_metric.sql / seckill_step1_schema.sql 补齐）
CREATE TABLE IF NOT EXISTS orders (
    id               BIGINT        NOT NULL AUTO_INCREMENT,
    order_no         VARCHAR(32)   NOT NULL COMMENT '订单号（SG + 时间戳 + 3 位随机）',
    user_id          BIGINT        NOT NULL,
    status           VARCHAR(16)   NOT NULL COMMENT '待支付/待发货/待收货/已完成/已取消',
    item_amount      DECIMAL(10,2) NOT NULL COMMENT '商品总额',
    ship_fee         DECIMAL(10,2) NOT NULL DEFAULT 0.00 COMMENT '运费',
    discount         DECIMAL(10,2) NOT NULL DEFAULT 0.00 COMMENT '优惠减免',
    pay_amount       DECIMAL(10,2) NOT NULL COMMENT '应付金额',
    address_snapshot JSON          NULL     COMMENT '下单时收货地址快照',
    user_coupon_id   BIGINT        NULL     COMMENT '使用的用户券 id',
    created_at       DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ship_time        DATETIME      NULL     COMMENT '发货时间',
    receive_time     DATETIME      NULL     COMMENT '确认收货时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_no (order_no),
    KEY idx_orders_user_created (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='订单主表';

-- 10) 订单明细
CREATE TABLE IF NOT EXISTS order_items (
    id           BIGINT        NOT NULL AUTO_INCREMENT,
    order_id     BIGINT        NOT NULL,
    product_id   BIGINT        NOT NULL,
    product_name VARCHAR(100)  NOT NULL COMMENT '下单时商品名称快照',
    spec         VARCHAR(50)   NOT NULL DEFAULT '默认' COMMENT '下单时规格快照',
    price        DECIMAL(10,2) NOT NULL COMMENT '下单时单价快照',
    quantity     INT           NOT NULL,
    created_at   DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_order_items_order (order_id),
    KEY idx_order_items_product (product_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='订单明细';

-- 11) 商品评价
CREATE TABLE IF NOT EXISTS reviews (
    id           BIGINT        NOT NULL AUTO_INCREMENT,
    product_id   BIGINT        NOT NULL,
    user_id      BIGINT        NOT NULL,
    order_id     BIGINT        NOT NULL,
    rating       TINYINT       NOT NULL COMMENT '1~5 星',
    content      VARCHAR(1000) NOT NULL COMMENT '评价内容',
    spec         VARCHAR(50)   NOT NULL DEFAULT '默认',
    useful_count INT           NOT NULL DEFAULT 0 COMMENT '有用点赞总数',
    status       TINYINT       NOT NULL DEFAULT 1 COMMENT '1=正常，0=隐藏',
    created_at   DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_item (order_id, product_id, spec),
    KEY idx_reviews_product_status (product_id, status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商品评价';

-- 12) 评价“有用”点赞明细
CREATE TABLE IF NOT EXISTS review_useful (
    review_id  BIGINT   NOT NULL,
    user_id    BIGINT   NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (review_id, user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='评价有用点赞';

-- 13) 客服会话
CREATE TABLE IF NOT EXISTS agent_conversations (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    user_id       BIGINT       NOT NULL,
    title         VARCHAR(100) NOT NULL DEFAULT '官方客服',
    last_message  VARCHAR(255) NOT NULL DEFAULT '',
    message_count INT          NOT NULL DEFAULT 0,
    last_at       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_agent_conv_user_last (user_id, last_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='智能客服会话';

-- 14) 客服消息
CREATE TABLE IF NOT EXISTS agent_messages (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    conversation_id BIGINT      NOT NULL,
    role            VARCHAR(16) NOT NULL COMMENT 'user / assistant',
    content         TEXT        NOT NULL,
    token_count     INT         NOT NULL DEFAULT 0,
    extra           JSON        NULL     COMMENT '扩展元数据：clientMessageId / replyId / ui_action / approval',
    created_at      DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_agent_msg_conv_id (conversation_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='智能客服消息';

SELECT 'BASE_SCHEMA_OK' AS result;
