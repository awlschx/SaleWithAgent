-- Agent 写操作幂等与审计表。
-- 设计：一个用户 + 一个 Idempotency-Key 只允许一条记录；业务动作与幂等记录在同一事务内完成，
-- 成功结果（Result data 的 JSON）缓存后重放直接返回，避免超时重试导致重复加购/重复加券/重复加购订单等。
CREATE TABLE IF NOT EXISTS agent_write_requests (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id BIGINT NOT NULL COMMENT '用户 id（来自网关注入的 X-User-Id）',
    idempotency_key VARCHAR(128) NOT NULL COMMENT '幂等键（由 Python Agent 写工具生成并随重试复用）',
    action VARCHAR(64) NOT NULL COMMENT '注册的 Agent 写动作 id',
    request_hash CHAR(64) NOT NULL COMMENT '动作 + 归一化参数的 SHA-256，防止同键不同参',
    status VARCHAR(16) NOT NULL COMMENT 'IN_PROGRESS / SUCCEEDED',
    response_json JSON NULL COMMENT '成功结果缓存（重放直接返回）',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_agent_write_user_key (user_id, idempotency_key),
    KEY idx_agent_write_user_time (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Agent 写操作幂等/审计记录';
