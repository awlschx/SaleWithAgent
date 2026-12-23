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
    attribute        VARCHAR(64) NOT NULL COMMENT '白名单属性，如 category/brand/budget_max/avoid',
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
