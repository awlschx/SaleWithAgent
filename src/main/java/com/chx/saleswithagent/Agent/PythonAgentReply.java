package com.chx.saleswithagent.Agent;

import com.chx.saleswithagent.Common.ReplyStatus;
import org.springframework.stereotype.Component;

/* Python Agent 接入接缝：当前为占位实现，后续在此把请求转发到 Python 服务。见 docs/Java-Python-Agent-接入指引.md */
@Component
public class PythonAgentReply implements replyProvider {
    @Override
    public Reply reply(Long conversationId, Long currentMessageId, String userMessage) {
        Reply reply = Reply.ai("导购助手正在接入 Python Agent 服务，暂未启用。");
        reply.setStatus(ReplyStatus.PENDING_HUMAN);
        return reply;
    }
}