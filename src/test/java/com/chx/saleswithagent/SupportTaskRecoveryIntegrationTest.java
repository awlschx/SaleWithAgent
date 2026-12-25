package com.chx.saleswithagent;

import com.chx.saleswithagent.Agent.PythonAgentStream;
import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Repository.SupportRepository;
import com.chx.saleswithagent.Service.Impl.AgentTurnRecoveryService;
import com.chx.saleswithagent.VO.MessageVO;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P0 稳定性回归：
 * - 客服轮次任务与租约（同会话串行、幂等重试、租约 fencing、过期恢复）；
 * - 写阶段任务恢复不盲目重放；
 * - HITL 审批绑定唯一卡片 id、过期/重复确认拒绝。
 */
@SpringBootTest
@Transactional
class SupportTaskRecoveryIntegrationTest {

    private static final long USER_ID = 900001L;

    @Resource
    private SupportRepository supportRepository;
    @Resource
    private AgentTurnRecoveryService recoveryService;
    @Resource
    private JdbcTemplate jdbc;
    @MockitoBean
    private PythonAgentStream pythonAgentStream;

    @AfterEach
    void clearContext() {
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
            ps.setString(2, "stability-test");
            ps.setString(3, "");
            return ps;
        }, keyHolder);
        return keyHolder.getKey().intValue();
    }

    @Test
    void conversationSerializesTurnsAndFencesStaleLease() {
        int conversation = createConversation();
        var first = supportRepository.beginTurn(conversation, "你好", "key-1");
        assertTrue(first.created());
        assertTrue(first.hasLease());

        // 同幂等键重试不重复创建任务，也不重复调 Agent
        var retry = supportRepository.beginTurn(conversation, "你好", "key-1");
        assertFalse(retry.created());
        assertFalse(retry.hasLease());
        assertNull(retry.reply());
        assertEquals(first.userMessage().getId(), retry.userMessage().getId());

        // 同会话新消息在第一条任务未完成前被拒绝
        assertThrows(BizException.class,
                () -> supportRepository.beginTurn(conversation, "第二条消息", "key-2"));

        // 错误租约令牌不能写入回复/完成任务
        assertThrows(IllegalStateException.class, () -> supportRepository.completeTurn(
                conversation, first.userMessage().getId(), "错误租约", null,
                first.taskId(), "wrong-token"));

        MessageVO reply = supportRepository.completeTurn(conversation, first.userMessage().getId(),
                "正常回复", null, first.taskId(), first.leaseToken());
        assertNotNull(reply);
        assertEquals("SUCCEEDED", jdbc.queryForObject(
                "SELECT status FROM agent_turn_tasks WHERE id = ?", String.class, first.taskId()));

        // 完成后同幂等键返回原回复；新消息可以继续
        var replay = supportRepository.beginTurn(conversation, "你好", "key-1");
        assertFalse(replay.created());
        assertFalse(replay.hasLease());
        assertEquals(reply.getId(), replay.reply().getId());
        var second = supportRepository.beginTurn(conversation, "第二条消息", "key-2");
        assertTrue(second.hasLease());
        assertNotNull(supportRepository.completeTurn(conversation, second.userMessage().getId(),
                "第二条回复", null, second.taskId(), second.leaseToken()));
    }

    @Test
    void expiredTaskCanBeRecoveredWithNewLeaseAndOldWorkerIsFenced() {
        int conversation = createConversation();
        var turn = supportRepository.beginTurn(conversation, "恢复任务", "recover-key");
        jdbc.update("UPDATE agent_turn_tasks SET lease_expires_at = DATE_SUB(NOW(3), INTERVAL 1 SECOND) " +
                "WHERE id = ?", turn.taskId());

        List<SupportRepository.AgentTurnTask> recoverable =
                supportRepository.findRecoverableTasks(10, 20);
        assertTrue(recoverable.stream().anyMatch(t -> t.id() == turn.taskId()));
        String newToken = supportRepository.claimRecoverableTask(turn.taskId(), 20);
        assertNotNull(newToken);
        assertFalse(supportRepository.renewTaskLease(turn.taskId(), turn.leaseToken()),
                "旧 worker 的租约令牌必须失效");
        assertTrue(supportRepository.renewTaskLease(turn.taskId(), newToken),
                "新持有者可以续租");
        assertThrows(IllegalStateException.class, () -> supportRepository.completeTurn(
                conversation, turn.userMessage().getId(), "旧 worker 回复", null,
                turn.taskId(), turn.leaseToken()));

        when(pythonAgentStream.stream(eq(conversation), any(MessageVO.class), anyLong(),
                eq("恢复任务"), eq(USER_ID), eq(turn.taskId()), eq(newToken)))
                .thenAnswer(invocation -> (StreamingResponseBody) out ->
                        supportRepository.completeTurn(conversation, turn.userMessage().getId(),
                                "恢复成功", null, turn.taskId(), newToken));

        recoveryService.recoverTask(turn.taskId(), newToken);

        var messages = supportRepository.getMessages(conversation, 10, null).getItems();
        assertTrue(messages.stream().anyMatch(m -> "恢复成功".equals(m.getContent())));
        assertEquals("SUCCEEDED", jdbc.queryForObject(
                "SELECT status FROM agent_turn_tasks WHERE id = ?", String.class, turn.taskId()));
    }

    @Test
    void writeStartedRecoveryDoesNotBlindlyReplayAgent() {
        int conversation = createConversation();
        var turn = supportRepository.beginTurn(conversation, "取消订单", "write-key");
        assertTrue(supportRepository.markTaskWriteStarted(turn.taskId(), turn.leaseToken(),
                "order_cancel", "action-abc"));
        jdbc.update("UPDATE agent_turn_tasks SET lease_expires_at = DATE_SUB(NOW(3), INTERVAL 1 SECOND) " +
                "WHERE id = ?", turn.taskId());
        String newToken = supportRepository.claimRecoverableTask(turn.taskId(), 20);
        assertNotNull(newToken);

        // 已有成功写回执：恢复后必须不重跑 Agent，只写入需要人工核对的回复
        jdbc.update("INSERT INTO agent_write_requests " +
                        "(user_id, idempotency_key, action, request_hash, status, response_json) " +
                        "VALUES (?, ?, ?, ?, 'SUCCEEDED', CAST(? AS JSON))",
                USER_ID, "action-abc", "order_cancel", "hash", "{\"ok\":true}");
        recoveryService.recoverTask(turn.taskId(), newToken);

        verifyNoInteractions(pythonAgentStream);
        var messages = supportRepository.getMessages(conversation, 10, null).getItems();
        MessageVO assistant = messages.getLast();
        assertTrue(assistant.getContent().contains("成功执行回执"), assistant.getContent());
        assertTrue(assistant.getContent().contains("未自动重试"), assistant.getContent());
        assertEquals("NEEDS_REVIEW", jdbc.queryForObject(
                "SELECT status FROM agent_turn_tasks WHERE id = ?", String.class, turn.taskId()));
    }

    @Test
    void approvalConfirmationIsBoundToPendingCardAndExpires() {
        int conversation = createConversation();
        MessageVO card = supportRepository.insertReply(conversation,
                "该操作需要你确认后才会执行，请查看下方确认卡片。", "assistant",
                "{\"approval\":{\"id\":\"appr-1\",\"kind\":\"action_write\",\"status\":\"pending\"," +
                        "\"action\":\"order_cancel\",\"action_id\":\"action-1\"}}");

        // 没有卡片 id 的文本确认必须被拒绝
        assertThrows(BizException.class,
                () -> supportRepository.beginTurn(conversation, "确认执行", "plain-confirm"));
        // 带唯一 card id 的确认成功，并立即把卡片置为 approved
        var turn = supportRepository.beginTurn(conversation, "确认执行", "bound-confirm", "appr-1");
        assertTrue(turn.hasLease());
        var task = supportRepository.getTask(turn.taskId());
        assertEquals("appr-1", task.approvalId());
        assertEquals("action-1", task.approvalActionId());
        assertEquals("approved", jdbc.queryForObject(
                "SELECT JSON_UNQUOTE(JSON_EXTRACT(extra, '$.approval.status')) FROM agent_messages WHERE id = ?",
                String.class, card.getId()));
        supportRepository.completeTurn(conversation, turn.userMessage().getId(), "已处理", null,
                turn.taskId(), turn.leaseToken());

        // 同一卡片换一个幂等键重复确认被拒绝
        assertThrows(BizException.class,
                () -> supportRepository.beginTurn(conversation, "取消", "duplicate-confirm", "appr-1"));

        // 过期卡片不可确认
        MessageVO expired = supportRepository.insertReply(conversation,
                "旧确认卡片", "assistant",
                "{\"approval\":{\"id\":\"appr-old\",\"kind\":\"action_write\",\"status\":\"pending\"," +
                        "\"action\":\"order_cancel\",\"action_id\":\"action-old\"}}");
        jdbc.update("UPDATE agent_messages SET created_at = DATE_SUB(NOW(), INTERVAL 10000 SECOND) WHERE id = ?",
                expired.getId());
        assertThrows(BizException.class,
                () -> supportRepository.beginTurn(conversation, "确认执行", "expired-confirm", "appr-old"));
    }
}
