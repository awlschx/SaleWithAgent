package com.chx.saleswithagent.Outbox;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * Outbox 事件行。
 *
 * payload 存原始 JSON 字符串，交给各消费者按需解析，避免事件模型与消费者 DTO 强耦合。
 */
@Data
public class OutboxEvent {

    private Long id;
    private String eventId;
    private String aggregateType;
    private String aggregateId;
    private String eventType;
    private String payload;

    /** 0 NEW / 1 PROCESSING / 2 SENT / 3 FAILED */
    private Integer status;
    private Integer retryCount;
    private LocalDateTime nextRetryAt;
    private LocalDateTime lockedUntil;
    /** 本次领取的唯一租约令牌；状态更新必须携带，防止过期 worker 覆盖新持有者结果。 */
    private String leaseToken;
    private String lastError;
    private String traceId;
    private LocalDateTime createdAt;
    private LocalDateTime publishedAt;
}
