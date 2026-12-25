package com.chx.saleswithagent.VO;

import lombok.Data;

/*
*发送消息的返回结构
*userMessage：落库后的用户消息（带真实 id 与时间，前端用它替换本地临时消息）
*reply：落库后的助手消息（AI 失败时可能为 null）
 *
 */
@Data
public class SendMessageVO {

    private MessageVO userMessage;
    private MessageVO reply;

    public String getStatus() {
        return reply == null ? "AWAITING_REPLY" : "SENT";
    }

    public static SendMessageVO of(MessageVO userMessage, MessageVO reply) {
        SendMessageVO vo = new SendMessageVO();
        vo.userMessage = userMessage;
        vo.reply = reply;
        return vo;
    }
}
