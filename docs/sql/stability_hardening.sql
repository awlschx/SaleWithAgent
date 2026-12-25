-- ============================================================
-- 稳定性加固迁移（幂等，可重复执行）
-- 1) 客服任务异常恢复 / 会话并发控制 / HITL 绑定：agent_turn_tasks
-- 2) Outbox 租约令牌：outbox_event.lease_token
-- 3) 语义记忆向量同步重试：user_memory.vector_* 字段
-- 4) 死信恢复闭环：dead_letter_event / dead_letter_replay_audit
-- ============================================================
USE saleswithagent;

-- ------------------------------------------------------------
-- 1) 客服任务表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS agent_turn_tasks (
    id                 BIGINT NOT NULL AUTO_INCREMENT COMMENT '任务主键',
    conversation_id    BIGINT NOT NULL COMMENT '会话 id',
    user_message_id    BIGINT NOT NULL COMMENT '本轮用户消息 id（agent_messages.id）',
    user_id            BIGINT NOT NULL COMMENT '用户 id',
    content            TEXT NOT NULL COMMENT '本轮用户消息内容快照（恢复时使用）',
    status             VARCHAR(16) NOT NULL DEFAULT 'PENDING'
                       COMMENT 'PENDING/PROCESSING/SUCCEEDED/FAILED/NEEDS_REVIEW',
    lease_owner        VARCHAR(128) NULL COMMENT '当前持有租约的实例',
    lease_token        CHAR(36) NULL COMMENT '租约令牌（fencing token）',
    lease_expires_at   DATETIME(3) NULL COMMENT '租约到期时间',
    attempt_count      INT NOT NULL DEFAULT 0 COMMENT '已领取执行次数',
    approval_id        VARCHAR(64) NULL COMMENT 'HITL 审批卡片唯一 id',
    approval_action_id VARCHAR(128) NULL COMMENT 'HITL 动作唯一 id（写幂等键）',
    write_started      TINYINT NOT NULL DEFAULT 0 COMMENT '是否已进入写操作阶段（恢复时不盲目重试）',
    write_action       VARCHAR(64) NULL COMMENT '写动作名',
    write_action_id    VARCHAR(128) NULL COMMENT '写动作幂等键',
    last_error         VARCHAR(512) NULL COMMENT '最近一次失败/恢复说明',
    created_at         DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at         DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    completed_at       DATETIME(3) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_agent_turn_user_message (user_message_id),
    KEY idx_agent_turn_conv_status (conversation_id, status),
    KEY idx_agent_turn_recovery (status, lease_expires_at, updated_at),
    KEY idx_agent_turn_user (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='客服轮次任务：异常恢复/租约/并发/HITL 绑定';

-- ------------------------------------------------------------
-- 2) Outbox 租约令牌
-- ------------------------------------------------------------
SET @outbox_col := (
    SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'outbox_event' AND column_name = 'lease_token'
);
SET @outbox_ddl := IF(@outbox_col = 0,
    'ALTER TABLE outbox_event ADD COLUMN lease_token CHAR(36) NULL COMMENT ''本次领取的唯一租约令牌'' AFTER locked_until',
    'SELECT 1');
PREPARE stmt FROM @outbox_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- ------------------------------------------------------------
-- 3) 语义记忆向量同步重试字段
-- ------------------------------------------------------------
SET @mem_col := (
    SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'user_memory' AND column_name = 'vector_status'
);
SET @mem_ddl := IF(@mem_col = 0,
    'ALTER TABLE user_memory ADD COLUMN vector_status VARCHAR(16) NOT NULL DEFAULT ''PENDING'' COMMENT ''PENDING/SYNCED/FAILED'' AFTER status',
    'SELECT 1');
PREPARE stmt FROM @mem_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @mem_col := (
    SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'user_memory' AND column_name = 'vector_attempts'
);
SET @mem_ddl := IF(@mem_col = 0,
    'ALTER TABLE user_memory ADD COLUMN vector_attempts INT NOT NULL DEFAULT 0 COMMENT ''向量同步尝试次数'' AFTER vector_status',
    'SELECT 1');
PREPARE stmt FROM @mem_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @mem_col := (
    SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'user_memory' AND column_name = 'vector_last_error'
);
SET @mem_ddl := IF(@mem_col = 0,
    'ALTER TABLE user_memory ADD COLUMN vector_last_error VARCHAR(512) NULL AFTER vector_attempts',
    'SELECT 1');
PREPARE stmt FROM @mem_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @mem_col := (
    SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'user_memory' AND column_name = 'vector_next_retry_at'
);
SET @mem_ddl := IF(@mem_col = 0,
    'ALTER TABLE user_memory ADD COLUMN vector_next_retry_at DATETIME(3) NULL AFTER vector_last_error',
    'SELECT 1');
PREPARE stmt FROM @mem_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @mem_col := (
    SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'user_memory' AND column_name = 'vector_synced_at'
);
SET @mem_ddl := IF(@mem_col = 0,
    'ALTER TABLE user_memory ADD COLUMN vector_synced_at DATETIME(3) NULL AFTER vector_next_retry_at',
    'SELECT 1');
PREPARE stmt FROM @mem_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @mem_idx := (
    SELECT COUNT(*) FROM information_schema.statistics
    WHERE table_schema = DATABASE() AND table_name = 'user_memory' AND index_name = 'idx_user_memory_vector_retry'
);
SET @mem_ddl := IF(@mem_idx = 0,
    'ALTER TABLE user_memory ADD INDEX idx_user_memory_vector_retry (status, vector_status, vector_next_retry_at)',
    'SELECT 1');
PREPARE stmt FROM @mem_ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- ------------------------------------------------------------
-- 4) 死信事件 / 重放审计
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS dead_letter_event (
    id                   BIGINT NOT NULL AUTO_INCREMENT,
    source_type          VARCHAR(24) NOT NULL COMMENT 'OUTBOX / KAFKA_DLT',
    source_ref           VARCHAR(160) NOT NULL COMMENT 'OUTBOX=event_id；KAFKA_DLT=topic:partition:offset',
    topic                VARCHAR(128) NULL COMMENT 'DLT topic（KAFKA_DLT）',
    partition_no         INT NULL,
    offset_no            BIGINT NULL,
    original_topic       VARCHAR(128) NULL COMMENT '失败前原始 topic',
    original_partition   INT NULL,
    original_offset      BIGINT NULL,
    event_id             VARCHAR(64) NULL,
    event_type           VARCHAR(64) NULL,
    aggregate_id         VARCHAR(128) NULL,
    message_key          VARCHAR(255) NULL,
    payload              LONGTEXT NULL,
    error_message        VARCHAR(1024) NULL,
    trace_id             VARCHAR(64) NULL,
    status               VARCHAR(16) NOT NULL DEFAULT 'OPEN' COMMENT 'OPEN/REPLAYED/RESOLVED/IGNORED',
    replay_count         INT NOT NULL DEFAULT 0,
    last_replayed_at     DATETIME(3) NULL,
    last_replay_result   VARCHAR(64) NULL,
    created_at           DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at           DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_dead_letter_source_ref (source_type, source_ref),
    KEY idx_dead_letter_status (status, created_at),
    KEY idx_dead_letter_event (event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='失败事件（Outbox FAILED / Kafka DLT）查询与重放';

CREATE TABLE IF NOT EXISTS dead_letter_replay_audit (
    id           BIGINT NOT NULL AUTO_INCREMENT,
    failure_id   BIGINT NOT NULL,
    operator_id  BIGINT NOT NULL,
    request_id   VARCHAR(128) NOT NULL,
    result       VARCHAR(32) NOT NULL COMMENT 'SUCCEEDED/FAILED/ALREADY_PROCESSED',
    detail       VARCHAR(1024) NULL,
    created_at   DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_dead_letter_replay_request (request_id),
    KEY idx_dead_letter_audit_failure (failure_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='死信人工重放审计';

SELECT 'STABILITY_HARDENING_SCHEMA_OK' AS result;
