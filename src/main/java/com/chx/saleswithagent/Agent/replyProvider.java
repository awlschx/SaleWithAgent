package com.chx.saleswithagent.Agent;

public interface replyProvider {
    Reply reply (Long conversationId , Long currentMessageId ,String userMessage);
}
