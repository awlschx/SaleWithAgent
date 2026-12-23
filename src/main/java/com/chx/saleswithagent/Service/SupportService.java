package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.SliceResult;
import com.chx.saleswithagent.VO.MessageVO;
import com.chx.saleswithagent.VO.SendMessageVO;
import com.chx.saleswithagent.VO.SupportVO;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

public interface SupportService {
    PageResult<SupportVO> getConversations(int page, int size);

    SliceResult<MessageVO> getMessages(int conversationId, int limit, Long cursor);

    SendMessageVO sendMessage(int id, String message);

    /** SSE 流式发送：用户消息同步落库，助手回复在流结束时落库 */
    StreamingResponseBody sendMessageStream(int id, String message);

    /** 用户已在业务界面完成操作后，仅从助手消息中移除对应操作卡片，保留回复正文（校验当前用户归属） */
    boolean retireOperationCard(int conversationId, long messageId);
}
