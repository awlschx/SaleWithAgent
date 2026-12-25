package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 语义记忆元数据视图（MySQL 权威；Milvus 仅保存向量索引与检索字段）。
 */
@Data
public class UserMemoryVO {
    private Long id;
    private Long userId;
    private String memoryType;
    private String content;
    private String sourceId;
    private Long sourceConversationId;
    private Long sourceTurnId;
    private String status;
    /** PENDING / SYNCING / SYNCED / FAILED（MySQL 权威记录，Milvus 向量同步状态） */
    private String vectorStatus;
    private LocalDateTime createdAt;
}
