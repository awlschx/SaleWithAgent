package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 告警事件历史/处置视图：一次告警从触发到恢复是一条记录 */
@Data
public class SeckillAlertVO {
    private Long id;
    private String alertKey;
    private String alertType;
    private String severity;
    private String message;
    private BigDecimal metricValue;
    private BigDecimal thresholdValue;
    private String status;
    private LocalDateTime firstTriggeredAt;
    private LocalDateTime lastSeenAt;
    private LocalDateTime resolvedAt;
    private Integer occurrenceCount;

    private boolean acked;
    private Long ackedBy;
    private String ackedByName;
    private LocalDateTime ackedAt;
    private String ackNote;

    private LocalDateTime silencedUntil;
    private Long silencedBy;
    private String silencedByName;
    private LocalDateTime silencedAt;
    private String silenceReason;

    private boolean notified;
    private LocalDateTime notifiedAt;

    /** 当前是否处于静默期（服务端按查询时刻计算） */
    private boolean silenced;
    /** OPEN 且已确认或静默中：不再重复通知 */
    private boolean suppressed;
}
