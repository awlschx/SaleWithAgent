package com.chx.saleswithagent.Config;

import com.openai.models.ChatModel;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Configuration;

@Configuration
public class AiConfig {

    /*
    *包装chatmodel，统一管理tools和系统提示词
    *
     */
    public ChatClient createChatClient(ChatClient.Builder builder) {
        return builder.defaultSystem("")
                .build();
    }
}
