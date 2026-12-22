-- 秒杀告警事件历史：一次告警从触发到恢复是一条记录；同一 alert_key 同时只允许一条 OPEN。
-- 幂等：可重复执行。
CREATE TABLE IF NOT EXISTS seckill_alert_event (
    id BIGINT NOT NULL AUTO_INCREMENT,
    alert_key VARCHAR(128) NOT NULL COMMENT '稳定告警键，如 reconcile_open / outbox_backlog / counter_failed:<name>',
    alert_type VARCHAR(64) NOT NULL COMMENT '告警类型，便于筛选/分组',
    severity VARCHAR(16) NOT NULL DEFAULT 'WARNING' COMMENT 'WARNING / CRITICAL',
    message VARCHAR(512) NOT NULL COMMENT '触发时文案，条件持续时更新',
    metric_value DECIMAL(18,2) NULL COMMENT '指标值',
    threshold_value DECIMAL(18,2) NULL COMMENT '阈值（可选）',
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN' COMMENT 'OPEN / RESOLVED',
    first_triggered_at DATETIME(3) NOT NULL,
    last_seen_at DATETIME(3) NOT NULL COMMENT '最近一次巡检仍命中该告警的时间',
    resolved_at DATETIME(3) NULL,
    occurrence_count INT NOT NULL DEFAULT 1,
    acked TINYINT NOT NULL DEFAULT 0 COMMENT '是否已确认，确认后不再重复飞书提醒',
    acked_by BIGINT NULL,
    acked_at DATETIME(3) NULL,
    ack_note VARCHAR(255) NULL,
    silenced_until DATETIME(3) NULL COMMENT '静默截止时间，静默期间不发送飞书提醒',
    silenced_by BIGINT NULL,
    silenced_at DATETIME(3) NULL,
    silence_reason VARCHAR(255) NULL,
    notified TINYINT NOT NULL DEFAULT 0 COMMENT '是否至少发送过一次飞书通知',
    notified_at DATETIME(3) NULL COMMENT '最近一次飞书通知时间，用于提醒间隔',
    open_alert_key VARCHAR(128) GENERATED ALWAYS AS (
        CASE WHEN status = 'OPEN' THEN alert_key ELSE NULL END
    ) STORED COMMENT '用于保证同一告警键同时只有一条 OPEN',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_alert_open_key (open_alert_key),
    KEY idx_alert_status_triggered (status, first_triggered_at),
    KEY idx_alert_triggered (first_triggered_at),
    KEY idx_alert_key_status (alert_key, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='秒杀告警事件历史/确认/静默';
