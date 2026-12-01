package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.SliceResult;
import com.chx.saleswithagent.VO.MessageVO;
import com.chx.saleswithagent.VO.SendMessageVO;
import com.chx.saleswithagent.VO.SupportVO;

public interface SupportService {
    PageResult<SupportVO> getConversations(int page, int size);

    SliceResult<MessageVO> getMessages(int conversationId, int limit, Long cursor);

    SendMessageVO sendMessage(int id, String message);
}
