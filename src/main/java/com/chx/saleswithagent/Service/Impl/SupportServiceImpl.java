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
import org.springframework.beans.factory.annotation.Value;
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

    /**
     * 官方客服是平台级单一 Agent 身份，头像用统一配置下发（不是每个用户会话各自一份数据）；
     * 前端 api.js 已按 conversation.agentAvatar 映射，SupportView 优先展示接口头像。
     */
    @Value("${app.support.agent-avatar:img/support-avatar.png}")
    private String agentAvatar;

    @Override
    public PageResult<SupportVO> getConversations(int page, int size) {
        PageResult<SupportVO> result = supportRepository.getConversations(page, size);
        if (result.getItems() != null) {
            result.getItems().forEach(item -> item.setAgentAvatar(agentAvatar));
        }
        return result;
    }

    @Override
    public long createConversation() {
        return supportRepository.createConversation();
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
    public SendMessageVO sendMessage(int id, String message, String clientMessageId, String approvalId) {
        //用户消息先落库：保证刷新页面也能看到自己说的话；任务/租约在同事务内领取
        var turn = beginTurn(id, message, clientMessageId, approvalId);
        MessageVO userMessage = turn.userMessage();

        if (!turn.hasLease()) {
            // 幂等命中已完成回复，或同一会话/同一消息的任务仍由其他 worker 处理
            return SendMessageVO.of(userMessage, turn.reply());
        }
        //调模型；失败也要给前端一条可读的助手消息，不让页面卡在发送中
        Reply reply;
        try {
            reply = pythonAgentReply.reply((long) id, (long) userMessage.getId(), message);
            log.info(reply.toString());
        } catch (Exception e) {
            log.error("AI 回复失败 conversationId={} taskId={}", id, turn.taskId(), e);
            reply = Reply.ai("助手暂时不可用，请稍后再试");
        }

        //助手消息与任务完成在同一事务内落库；租约被接管时拒绝旧 worker 写入
        try {
            MessageVO replyMessage = supportRepository.completeTurn(id, userMessage.getId(),
                    reply.getContent(), null, turn.taskId(), turn.leaseToken());
            return SendMessageVO.of(userMessage, replyMessage);
        } catch (Exception e) {
            log.warn("客服任务回复落库失败（可能租约已被接管）conversationId={} taskId={} error={}",
                    id, turn.taskId(), e.toString());
            return SendMessageVO.of(userMessage, null);
        }
    }

    @Override
    public StreamingResponseBody sendMessageStream(int id, String message, String clientMessageId,
                                                   String approvalId) {
        // 用户消息在请求线程同步落库（和同步路径一致，刷新也能看到自己说的）；任务/租约同事务领取
        var turn = beginTurn(id, message, clientMessageId, approvalId);
        MessageVO userMessage = turn.userMessage();
        if (!turn.hasLease()) {
            return pythonAgentStream.replay(userMessage, turn.reply());
        }
        long userId = UserContext.requireUserId();
        long userMessageId = userMessage.getId();
        // 流式响应在 MVC 异步线程执行，UserContext/traceId 已在这里捕获并在流内恢复
        return pythonAgentStream.stream(id, userMessage, userMessageId, message, userId,
                turn.taskId(), turn.leaseToken());
    }

    private SupportRepository.Turn beginTurn(int id, String message, String clientMessageId, String approvalId) {
        return approvalId == null || approvalId.isBlank()
                ? supportRepository.beginTurn(id, message, clientMessageId)
                : supportRepository.beginTurn(id, message, clientMessageId, approvalId);
    }
}
