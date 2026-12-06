package com.chx.saleswithagent.Agent;

import com.chx.saleswithagent.Common.ReplyStatus;
import com.chx.saleswithagent.Common.UserContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/* Python Agent 接入接缝：当前为占位实现，后续在此把请求转发到 Python 服务。见 docs/Java-Python-Agent-接入指引.md */
@Slf4j
@Component
public class PythonAgentReply implements replyProvider {

    private final RestClient restClient;

    public PythonAgentReply(@Value("${app.agent.base_url}") String baseUrl) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(3000);
        requestFactory.setReadTimeout(60000);
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory).build();
    }

    record agentRequestBody(String message, Long conversationId, Long currentMessageId, long userId){

    }
    record ChatResp(String content, String status) {}
    @Override
    public Reply reply(Long conversationId, Long currentMessageId, String userMessage) {
        ChatResp body = restClient.post()
                .uri("/agent/chat")
                .body(new agentRequestBody(userMessage, conversationId, currentMessageId, UserContext.getUserId()))
                .contentType(MediaType.APPLICATION_JSON)
                .retrieve()
                .body(ChatResp.class);

        log.info("body    {}",body.toString());
        Reply reply = null;
        if (body != null) {
            reply = Reply.ai(body.content());
        }
        if (reply != null) {
            reply.setStatus(ReplyStatus.PENDING_HUMAN);
        }
        return reply;
    }
}