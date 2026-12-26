package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.SliceResult;
import com.chx.saleswithagent.VO.MessageVO;
import com.chx.saleswithagent.VO.SendMessageVO;
import com.chx.saleswithagent.VO.SupportVO;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

public interface SupportService {
    PageResult<SupportVO> getConversations(int page, int size);
    long createConversation();

    SliceResult<MessageVO> getMessages(int conversationId, int limit, Long cursor);

    default SendMessageVO sendMessage(int id, String message, String clientMessageId) {
        return sendMessage(id, message, clientMessageId, null);
    }

    /** 发送消息；approvalId 非空时必须绑定同一会话中未过期的 pending 审批卡片。 */
    SendMessageVO sendMessage(int id, String message, String clientMessageId, String approvalId);

    /** SSE 流式发送：用户消息同步落库，助手回复在流结束时落库 */
    default StreamingResponseBody sendMessageStream(int id, String message, String clientMessageId) {
        return sendMessageStream(id, message, clientMessageId, null);
    }

    StreamingResponseBody sendMessageStream(int id, String message, String clientMessageId, String approvalId);

    /** 用户已在业务界面完成操作后，仅从助手消息中移除对应操作卡片，保留回复正文（校验当前用户归属） */
    boolean retireOperationCard(int conversationId, long messageId);
}
