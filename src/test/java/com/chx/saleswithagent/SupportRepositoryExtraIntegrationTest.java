package com.chx.saleswithagent;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Repository.SupportRepository;
import com.chx.saleswithagent.Result.SliceResult;
import com.chx.saleswithagent.VO.MessageVO;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 agent_messages.extra 已有 JSON 扩展列能持久化/读回 Agent UI 操作入口（extra.ui_action），
 * 同时兼容旧的三参数 insertReply（不带 extra）。
 */
@SpringBootTest
@Transactional
class SupportRepositoryExtraIntegrationTest {

    private static final long USER_ID = 900001L;

    @Resource
    private SupportRepository supportRepository;
    @Resource
    private JdbcTemplate jdbc;

    @AfterEach
    void cleanupContext() {
        UserContext.clear();
    }

    private int createConversation() {
        UserContext.setUserId(USER_ID);
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO agent_conversations (user_id, title, last_message, last_at) VALUES (?, ?, ?, NOW())",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, USER_ID);
            ps.setString(2, "ui-action-test");
            ps.setString(3, "");
            return ps;
        }, keyHolder);
        return keyHolder.getKey().intValue();
    }

    @Test
    void persistsAndReadsUiActionExtra() {
        int conversationId = createConversation();
        String extra = "{\"ui_action\":{\"action\":\"order_cancel\",\"params\":{\"orderNo\":\"SG1\"},\"requires_user_confirm\":true}}";

        MessageVO saved = supportRepository.insertReply(
                conversationId, "请点击下方操作卡片打开订单详情，核对后由您在页面确认。", "assistant", extra);
        assertNotNull(saved.getExtra());
        assertEquals("order_cancel", saved.getExtra().path("ui_action").path("action").asText());
        assertEquals("SG1", saved.getExtra().path("ui_action").path("params").path("orderNo").asText());
        assertTrue(saved.getExtra().path("ui_action").path("requires_user_confirm").asBoolean());

        SliceResult<MessageVO> slice = supportRepository.getMessages(conversationId, 10, null);
        assertEquals(1, slice.getItems().size());
        MessageVO loaded = slice.getItems().getFirst();
        assertNotNull(loaded.getExtra());
        assertEquals("order_cancel", loaded.getExtra().path("ui_action").path("action").asText());
        assertTrue(loaded.getExtra().path("ui_action").path("params").has("orderNo"));
    }

    @Test
    void legacyInsertReplyWithoutExtraStillWorks() {
        int conversationId = createConversation();
        MessageVO saved = supportRepository.insertReply(conversationId, "普通回复", "assistant");
        assertNull(saved.getExtra());

        SliceResult<MessageVO> slice = supportRepository.getMessages(conversationId, 10, null);
        assertEquals(1, slice.getItems().size());
        assertNull(slice.getItems().getFirst().getExtra());
    }
}
