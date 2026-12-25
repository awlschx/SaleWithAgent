package com.chx.saleswithagent.DTO;

import lombok.Data;

@Data
public class MessageRequest {
    private String clientMessageId;
    private String content;
    private String contentType;
    /** HITL 审批卡片唯一 id：确认/取消必须绑定待确认卡片，防止过期确认/重复确认 */
    private String approvalId;
}
