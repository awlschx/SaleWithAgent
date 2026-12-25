package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.Map;

/** 失败事件（Outbox FAILED / Kafka DLT）查询与重放视图 */
@Data
public class FailureEventVO {

    private long id;
    private String sourceType;
    private String sourceRef;
    private String topic;
    private Integer partitionNo;
    private Long offsetNo;
    private String originalTopic;
    private Integer originalPartition;
    private Long originalOffset;
    private String eventId;
    private String eventType;
    private String aggregateId;
    private String messageKey;
    private String payload;
    private String errorMessage;
    private String traceId;
    private String status;
    private int replayCount;
    private LocalDateTime lastReplayedAt;
    private String lastReplayResult;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /** 一致性校验结果（仅 check 接口填充）：CONSISTENT/INCONSISTENT/UNKNOWN + 证据 */
    private String consistencyStatus;
    private Map<String, Object> consistencyDetail;
    private Map<String, String> replayAudit;
}
