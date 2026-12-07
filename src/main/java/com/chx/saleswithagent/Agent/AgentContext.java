package com.chx.saleswithagent.Agent;

import lombok.Data;

/*
*获取上下文用的行：会话里的一条消息
*
 */
@Data
public class AgentContext {
    private String role;
    private String content;
}
