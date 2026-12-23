-- 用户画像（Java/MySQL 权威主数据）与行为推断统计。
-- 治理口径（用户确认方案 B）：按现有服务协议默认可生成长期画像，暂不强制单独同意；
-- 提供用户查看/清除接口；画像删除只清画像主数据与行为统计，不删除业务订单/评价等源数据。
USE saleswithagent;

-- 1) 画像主记录：版本用于缓存/并发失效与审计
CREATE TABLE IF NOT EXISTS user_profile (
    user_id    BIGINT NOT NULL COMMENT '用户 id',
    version    INT NOT NULL DEFAULT 1 COMMENT '画像版本（每次有效变更 +1）',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户画像主记录';

-- 2) 画像条目：显式偏好（用户亲口说明）与行为推断标签分开存
CREATE TABLE IF NOT EXISTS user_profile_entry (
    id               BIGINT NOT NULL AUTO_INCREMENT,
    user_id          BIGINT NOT NULL,
    entry_type       VARCHAR(16) NOT NULL COMMENT 'explicit=用户显式偏好 / inferred=行为推断标签',
    attribute        VARCHAR(64) NOT NULL COMMENT '开放属性 key（由 Agent 抽取并规范化，如 pet/allergy/favorite_color）',
    attribute_label  VARCHAR(100) NULL COMMENT '中文展示标签（动态属性由属性注册表提供）',
    value            VARCHAR(255) NOT NULL,
    confidence       DECIMAL(5,4) NOT NULL DEFAULT 1.0000,
    evidence_count   INT NOT NULL DEFAULT 1,
    source           VARCHAR(64) NULL COMMENT 'conversation / behavior 等',
    last_evidence_at DATETIME NULL,
    expires_at       DATETIME NULL COMMENT '推断标签过期时间；显式偏好默认不过期',
    created_at       DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at       DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_profile_entry (user_id, entry_type, attribute, value),
    KEY idx_profile_user_type (user_id, entry_type, expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户画像条目';

-- 2.1) 开放属性注册表：由 Agent 动态归纳属性，普通属性自动生效（无 pending/人工审核）；
--      服务端只做证据、敏感信息、结构与基数校验；标签唯一键用于自动合并同义标签。
CREATE TABLE IF NOT EXISTS user_profile_attribute (
    attribute_key   VARCHAR(64) NOT NULL COMMENT '规范化属性 key（snake_case/attr_<hash>）',
    attribute_label VARCHAR(100) NOT NULL COMMENT '中文展示标签，例如 宠物/过敏源/喜欢的颜色',
    value_type      VARCHAR(16) NOT NULL DEFAULT 'string' COMMENT 'string/number/boolean/list',
    cardinality     VARCHAR(16) NOT NULL DEFAULT 'multi' COMMENT 'single=新值覆盖 / multi=多值累积',
    sensitivity     VARCHAR(16) NOT NULL DEFAULT 'normal' COMMENT 'normal/restricted/forbidden',
    source          VARCHAR(16) NOT NULL DEFAULT 'llm' COMMENT 'seed/llm/behavior',
    created_at      DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (attribute_key),
    UNIQUE KEY uk_profile_attribute_label (attribute_label)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户画像开放属性注册表（自动生效，无 pending 审核）';

INSERT IGNORE INTO user_profile_attribute
    (attribute_key, attribute_label, value_type, cardinality, sensitivity, source)
VALUES
    ('category', '偏好品类', 'string', 'multi', 'normal', 'seed'),
    ('brand', '偏好品牌', 'string', 'multi', 'normal', 'seed'),
    ('flavor', '口味/风味', 'string', 'multi', 'normal', 'seed'),
    ('size', '尺码', 'string', 'single', 'normal', 'seed'),
    ('scene', '常用场景', 'string', 'single', 'normal', 'seed'),
    ('recipient', '常用对象', 'string', 'single', 'normal', 'seed'),
    ('budget_max', '最高预算', 'string', 'single', 'normal', 'seed'),
    ('budget_min', '最低预算', 'string', 'single', 'normal', 'seed'),
    ('avoid', '避开/忌口', 'string', 'multi', 'normal', 'seed'),
    ('style', '风格', 'string', 'multi', 'normal', 'seed'),
    ('other', '其他偏好', 'string', 'multi', 'normal', 'seed'),
    ('name', '称呼/姓名', 'string', 'single', 'normal', 'seed'),
    ('hobby', '兴趣爱好', 'string', 'multi', 'normal', 'seed'),
    ('interest', '兴趣', 'string', 'multi', 'normal', 'seed'),
    ('pet', '宠物', 'string', 'multi', 'normal', 'seed'),
    ('category_interest', '行为偏好品类', 'string', 'multi', 'normal', 'seed');

-- 3) 显式偏好证据：同来源幂等，便于解释“为什么记得”
CREATE TABLE IF NOT EXISTS user_profile_evidence (
    id            BIGINT NOT NULL AUTO_INCREMENT,
    user_id       BIGINT NOT NULL,
    entry_type    VARCHAR(16) NOT NULL,
    attribute     VARCHAR(64) NOT NULL,
    value         VARCHAR(255) NOT NULL,
    source_type   VARCHAR(32) NOT NULL COMMENT 'conversation 等',
    source_id     VARCHAR(128) NOT NULL COMMENT '会话+轮次等来源标识',
    evidence_text VARCHAR(500) NULL,
    confidence    DECIMAL(5,4) NOT NULL DEFAULT 1.0000,
    created_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_profile_evidence (user_id, source_type, source_id, attribute, value),
    KEY idx_profile_evidence_user (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户显式偏好证据';

-- 4) 行为日统计：Outbox/Kafka 消费者按事件增量写入；画像标签从滑动窗口计算
CREATE TABLE IF NOT EXISTS user_behavior_daily (
    user_id    BIGINT NOT NULL,
    stat_date  DATE NOT NULL,
    metric     VARCHAR(64) NOT NULL COMMENT 'order/favorite/cart_add/review 等',
    dimension  VARCHAR(128) NOT NULL COMMENT '商品类目等维度',
    delta      BIGINT NOT NULL DEFAULT 0 COMMENT '可正可负的增量（如收藏 +/-1、订单件数）',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, stat_date, metric, dimension),
    KEY idx_behavior_window (metric, stat_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户行为日统计（画像行为推断）';
