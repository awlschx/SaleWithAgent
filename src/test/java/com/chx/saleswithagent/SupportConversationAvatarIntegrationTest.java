package com.chx.saleswithagent;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.RegisterDTO;
import com.chx.saleswithagent.Service.LoginService;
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
import static org.junit.jupiter.api.Assertions.assertThrows;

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
    @Resource
    private LoginService loginService;

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @Test
    void newUserStartsWithOneConversationAndCannotAddANinth() {
        RegisterDTO registration = new RegisterDTO();
        registration.setPhone("19" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        registration.setPassword("test-only-password");
        long userId = loginService.register(registration).getLogin().getId();
        UserContext.setUserId(userId);
        String countSql = "SELECT COUNT(*) FROM agent_conversations WHERE user_id = ?";
        assertEquals(1, jdbc.queryForObject(countSql, Integer.class, userId));

        // 模拟已有账号的空列表，重复读取应返回同一条默认会话。
        jdbc.update("DELETE FROM agent_conversations WHERE user_id = ?", userId);
        long defaultId = supportService.getConversations(1, 20).getItems().getFirst().getId();
        assertEquals(defaultId, supportService.getConversations(1, 20).getItems().getFirst().getId());
        for (int i = 1; i < 8; i++) supportService.createConversation();
        assertEquals(ErrorCode.SUPPORT_CONVERSATION_LIMIT,
                assertThrows(BizException.class, supportService::createConversation).getErrorCode());
        assertEquals(8, jdbc.queryForObject(countSql, Integer.class, userId));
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
