package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Agent.PythonAgentReply;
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


@Service
@Slf4j
public class SupportServiceImpl implements SupportService {

    @Resource
    private SupportRepository supportRepository;
    @Resource
    private replyProvider agentReply;
    @Resource
    private PythonAgentReply pythonAgentReply;

    @Override
    public PageResult<SupportVO> getConversations(int page, int size) {
        return supportRepository.getConversations(page,size);
    }

    @Override
    public SliceResult<MessageVO> getMessages(int conversationId, int limit, Long cursor) {
        return supportRepository.getMessages(conversationId,limit,cursor);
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
}
