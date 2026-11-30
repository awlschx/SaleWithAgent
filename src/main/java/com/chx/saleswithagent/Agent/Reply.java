package com.chx.saleswithagent.Agent;

import com.chx.saleswithagent.Common.ReplyStatus;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;

@Data
@Slf4j
public class Reply {
    private String content;          // 回复正文（PENDING_HUMAN 时可为空）
    private ReplyStatus status;      // SENT / PENDING_HUMAN / FAILED
    private String senderType;       // AGENT / HUMAN

    public static Reply ai(String text) {
        Reply reply = new Reply();
        reply.content = text;
        reply.status = ReplyStatus.SENT;
        reply.senderType = "AGENT";
        return reply;
    }
}
