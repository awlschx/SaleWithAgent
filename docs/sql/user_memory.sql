-- 用户语义记忆元数据（MySQL 为权威；Milvus user_memories 只是向量索引）。
-- 方案 B：按服务协议默认生成；用户清除画像时一并清理本表与 Milvus 向量索引。
USE saleswithagent;

CREATE TABLE IF NOT EXISTS user_memory (
    id                     BIGINT NOT NULL AUTO_INCREMENT,
    user_id                BIGINT NOT NULL,
    memory_type            VARCHAR(32) NOT NULL DEFAULT 'conversation_summary' COMMENT 'conversation_summary/preference_note/service_note',
    content                VARCHAR(2000) NOT NULL COMMENT '语义记忆摘要（禁止存密码/手机号/完整地址等敏感信息）',
    content_hash           CHAR(64) NOT NULL COMMENT 'content SHA-256，用于重复写作判断/幂等',
    source_id              VARCHAR(128) NOT NULL COMMENT '来源幂等键，如 conversation:12:turn:34',
    source_conversation_id BIGINT NULL,
    source_turn_id         BIGINT NULL,
    status                 VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE/DELETED',
    created_at             DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at             DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_memory_source (user_id, source_id),
    KEY idx_user_memory_user_status (user_id, status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户语义记忆元数据（Milvus 的权威记录）';
