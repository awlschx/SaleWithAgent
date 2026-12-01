package com.chx.saleswithagent.Agent;


import com.chx.saleswithagent.Repository.SupportRepository;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

@Component
@Slf4j
public class AiReply implements replyProvider {


    //注入agent
    @Resource
    private ChatClient chatclient;
    @Resource
    private LeadingTools  leadingTools;
    @Resource
    private SupportRepository  supportRepository;
    @Override
    public Reply reply(Long conversationId, String userMessage) {
        String text = chatclient.prompt()
                .user(userMessage)
                .tools(leadingTools)
                .call()
                .content();
        log.info("replyText{}",text);
        return Reply.ai(text);
    }
}
