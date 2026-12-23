-- 举报中心 / 意见反馈落库（幂等迁移）
-- reports：举报中心提交记录（新增）
-- feedbacks：意见反馈提交记录（本地库已有同结构表，IF NOT EXISTS 保证全新环境也可初始化）
-- status：0=待处理，1=已处理（当前仅落库，后续管理端可扩展处理流转）

CREATE TABLE IF NOT EXISTS reports (
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    user_id    BIGINT       NOT NULL COMMENT '提交用户 ID',
    type       VARCHAR(20)  NOT NULL COMMENT '举报类型：商品问题/虚假宣传/违规内容/其他',
    target     VARCHAR(128) DEFAULT NULL COMMENT '涉及订单号或商品 ID（选填）',
    content    VARCHAR(500) NOT NULL COMMENT '举报内容',
    status     TINYINT      NOT NULL DEFAULT 0 COMMENT '0=待处理，1=已处理',
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_status_time (status, created_at),
    KEY idx_user_time (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='举报中心提交记录';

CREATE TABLE IF NOT EXISTS feedbacks (
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    user_id    BIGINT       NOT NULL COMMENT '提交用户 ID',
    type       VARCHAR(20)  NOT NULL COMMENT '反馈类型：功能建议/使用问题/界面体验/其他',
    content    VARCHAR(500) NOT NULL COMMENT '反馈内容',
    contact    VARCHAR(100) DEFAULT NULL COMMENT '联系方式（选填）',
    status     TINYINT      NOT NULL DEFAULT 0 COMMENT '0=待处理，1=已处理',
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_status_time (status, created_at),
    KEY idx_user_time (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='意见反馈提交记录';

SELECT 'REPORT_FEEDBACK_SCHEMA_OK' AS result;
