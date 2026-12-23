package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Agent.PythonAgentReply;
import com.chx.saleswithagent.Agent.PythonAgentStream;
import com.chx.saleswithagent.Agent.Reply;
import com.chx.saleswithagent.Agent.replyProvider;
import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Repository.SupportRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.SliceResult;
import com.chx.saleswithagent.Service.SupportService;
import com.chx.saleswithagent.VO.MessageVO;
import com.chx.saleswithagent.VO.SendMessageVO;
import com.chx.saleswithagent.VO.SupportVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;


@Service
@Slf4j
public class SupportServiceImpl implements SupportService {

    @Resource
    private SupportRepository supportRepository;
    @Resource
    private replyProvider agentReply;
    @Resource
    private PythonAgentReply pythonAgentReply;
    @Resource
    private PythonAgentStream pythonAgentStream;

    @Override
    public PageResult<SupportVO> getConversations(int page, int size) {
        return supportRepository.getConversations(page,size);
    }

    @Override
    public SliceResult<MessageVO> getMessages(int conversationId, int limit, Long cursor) {
        return supportRepository.getMessages(conversationId,limit,cursor);
    }

    @Override
    public boolean retireOperationCard(int conversationId, long messageId) {
        return supportRepository.retireOperationCard(conversationId, messageId);
    }

    @Override
    public SendMessageVO sendMessage(int id, String message) {
        //用户消息先落库：保证刷新页面也能看到自己说的话
        MessageVO userMessage = supportRepository.sendMessage(id, message, "user");

        //调模型；失败也要给前端一条可读的助手消息，不让页面卡在发送中
        Reply reply;
        try {
            reply = pythonAgentReply.reply((long) id, UserContext.getCurrentMessageId(),message);
            log.info(reply.toString());
        } catch (Exception e) {
            log.error("AI 回复失败 conversationId={}", id, e);
            reply = Reply.ai("助手暂时不可用，请稍后再试");
        }

        //助手消息同样落库，前端拿它渲染左侧气泡
        MessageVO replyMessage = supportRepository.insertReply(id, reply.getContent(), "assistant");

        return SendMessageVO.of(userMessage, replyMessage);
    }

    @Override
    public StreamingResponseBody sendMessageStream(int id, String message) {
        // 用户消息在请求线程同步落库（和同步路径一致，刷新也能看到自己说的）
        MessageVO userMessage = supportRepository.sendMessage(id, message, "user");
        long userId = UserContext.requireUserId();
        // insertMessage 刚把当前消息 id 写进 UserContext，Python 要用它做 beforeMessageId
        Long currentMessageId = UserContext.getCurrentMessageId();
        long userMessageId = currentMessageId == null ? userMessage.getId() : currentMessageId;
        // 流式响应在 MVC 异步线程执行，UserContext/traceId 已在这里捕获并在流内恢复
        return pythonAgentStream.stream(id, userMessage, userMessageId, message, userId);
    }
}
