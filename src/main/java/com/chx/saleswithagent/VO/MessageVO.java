package com.chx.saleswithagent.VO;

import lombok.Data;
import tools.jackson.databind.JsonNode;

import java.time.LocalDateTime;

@Data
public class MessageVO {
    private int id;
    private String role;
    private String content;
    /** 消息扩展元数据：当前用于持久化 Agent 的 UI 操作入口（extra.ui_action），旧消息为 null。 */
    private JsonNode extra;
    private LocalDateTime createdAt;
}
