package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.Agent.Reply;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Result.SliceResult;
import com.chx.saleswithagent.VO.MessageVO;
import com.chx.saleswithagent.VO.SupportVO;

import java.util.List;

public interface SupportService {
    PageResult<SupportVO> getConversations(int page, int size);

    SliceResult<MessageVO> getMessages(int conversationId, int limit, Long cursor);

    Reply sendMessage(int id, String message);
}
