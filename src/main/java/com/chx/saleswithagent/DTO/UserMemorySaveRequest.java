package com.chx.saleswithagent.DTO;

import lombok.Data;

/**
 * Python 语义记忆层写入一条用户记忆摘要（Java 校验并落 MySQL 权威元数据）。
 */
@Data
public class UserMemorySaveRequest {
    private String memoryType;
    private String content;
    private String sourceId;
    private Long sourceConversationId;
    private Long sourceTurnId;
}
