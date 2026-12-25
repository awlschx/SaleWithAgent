package com.chx.saleswithagent;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Service.SupportService;
import com.chx.saleswithagent.VO.SupportVO;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 客服会话列表接口应下发平台级客服头像（agentAvatar），供前端 api.js / SupportView 优先渲染。
 */
@SpringBootTest
@Transactional
class SupportConversationAvatarIntegrationTest {

    private static final long USER_ID = 900001L;

    @Resource
    private SupportService supportService;
    @Resource
    private JdbcTemplate jdbc;

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @Test
    void conversationsExposeConfiguredAgentAvatar() {
        UserContext.setUserId(USER_ID);
        String title = "avatar-test-" + System.nanoTime();
        jdbc.update("INSERT INTO agent_conversations (user_id, title, last_message, last_at) VALUES (?, ?, ?, NOW())",
                USER_ID, title, "您好，请问有什么可以帮您？");

        PageResult<SupportVO> page = supportService.getConversations(1, 20);
        SupportVO conversation = page.getItems().stream()
                .filter(item -> title.equals(item.getTitle()))
                .findFirst()
                .orElse(null);
        assertNotNull(conversation);
        assertEquals("img/support-avatar.png", conversation.getAgentAvatar());
    }
}
