package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;

@Data
public class SupportVO {
    private long id;
    private String title;
    private String lastMessage;
    private LocalDateTime lastAt;
    /** 官方客服头像（后端统一配置，前端 SupportView 按 agentAvatar 渲染） */
    private String agentAvatar;
}
