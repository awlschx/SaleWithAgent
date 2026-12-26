package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.Agent.AgentContext;
import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.SliceResult;
import com.chx.saleswithagent.VO.MessageVO;
import com.chx.saleswithagent.VO.SupportVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Repository
@Slf4j
public class SupportRepository {

    private static final int  LASTMESSAGE_LENGTH = 20;
    private static final int MAX_CONVERSATIONS = 8;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final String leaseOwner = "support-" + UUID.randomUUID();

    @Value("${app.support.task.lease-seconds:90}")
    private int taskLeaseSeconds = 90;

    @Value("${app.support.approval-ttl-seconds:900}")
    private int approvalTtlSeconds = 900;

    public SupportRepository(JdbcTemplate jdbc, NamedParameterJdbcTemplate namedJdbc) {
        this.jdbc = jdbc;
        this.namedJdbc = namedJdbc;
    }

    /** 任务状态：PENDING / PROCESSING / SUCCEEDED / FAILED / NEEDS_REVIEW */
    public record AgentTurnTask(
            long id, long conversationId, long userMessageId, long userId, String content,
            String status, String leaseToken, String leaseOwner, LocalDateTime leaseExpiresAt,
            int attemptCount, boolean writeStarted, String writeAction, String writeActionId,
            String approvalId, String approvalActionId, String lastError) {
    }

    private static final RowMapper<AgentTurnTask> TASK_MAPPER = (rs, i) -> new AgentTurnTask(
            rs.getLong("id"),
            rs.getLong("conversation_id"),
            rs.getLong("user_message_id"),
            rs.getLong("user_id"),
            rs.getString("content"),
            rs.getString("status"),
            rs.getString("lease_token"),
            rs.getString("lease_owner"),
            toLocal(rs.getTimestamp("lease_expires_at")),
            rs.getInt("attempt_count"),
            rs.getInt("write_started") != 0,
            rs.getString("write_action"),
            rs.getString("write_action_id"),
            rs.getString("approval_id"),
            rs.getString("approval_action_id"),
            rs.getString("last_error"));

    private static final String TASK_COLUMNS =
            "id, conversation_id, user_message_id, user_id, content, status, lease_token, lease_owner, " +
                    "lease_expires_at, attempt_count, write_started, write_action, write_action_id, " +
                    "approval_id, approval_action_id, last_error";

    private static LocalDateTime toLocal(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    /* 消息列与行映射：发送接口和列表接口共用，避免两处字段对不齐；extra 为已有 JSON 扩展列 */
    private static final String MESSAGE_SQL =
            "select id,role,content,extra,created_at from agent_messages";

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final RowMapper<MessageVO> MESSAGE_MAPPER = (rs, i) -> {
        MessageVO mvo = new MessageVO();
        mvo.setId(rs.getInt("id"));
        mvo.setRole(rs.getString("role"));
        mvo.setContent(rs.getString("content"));
        String extra = rs.getString("extra");
        if (extra != null && !extra.isBlank()) {
            try {
                JsonNode node = JSON.readTree(extra);
                mvo.setExtra(node);
            } catch (Exception ignore) {
                // 旧脏数据/非 JSON 扩展不阻断消息读取；按无 extra 处理
            }
        }
        var createdAt = rs.getTimestamp("created_at");
        mvo.setCreatedAt(createdAt == null ? null : createdAt.toLocalDateTime());
        return mvo;
    };

    private int conversationCount(long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM agent_conversations WHERE user_id = ?", Integer.class, userId);
    }

    private void lockConversationOwner(long userId) {
        // 锁定始终存在的用户行，空会话列表也能串行初始化。
        jdbc.queryForObject("SELECT id FROM users WHERE id = ? FOR UPDATE", Long.class, userId);
    }

    private long insertConversation(long userId, String title) {
        var params = new MapSqlParameterSource("userId", userId).addValue("title", title);
        var key = new GeneratedKeyHolder();
        namedJdbc.update("INSERT INTO agent_conversations (user_id, title, last_message, last_at) " +
                "VALUES (:userId, :title, '', NOW())", params, key, new String[]{"id"});
        return Objects.requireNonNull(key.getKey()).longValue();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int ensureDefaultConversation(long userId) {
        lockConversationOwner(userId);
        int count = conversationCount(userId);
        if (count == 0) {
            insertConversation(userId, "官方客服");
            return 1;
        }
        return count;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public long createConversation() {
        long userId = UserContext.requireUserId();
        int count = ensureDefaultConversation(userId);
        if (count >= MAX_CONVERSATIONS) {
            throw new BizException(ErrorCode.SUPPORT_CONVERSATION_LIMIT);
        }
        return insertConversation(userId, "客服对话 " + (count + 1));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PageResult<SupportVO> getConversations(int page, int size) {
        long userId = UserContext.requireUserId();
        int total = conversationCount(userId);
        if (total == 0) total = ensureDefaultConversation(userId);
        int offset = (page - 1)* size;
        String sql = "select id,title,last_message,last_at from agent_conversations where user_id = :userId " +
                "order by last_at desc ,id desc " +
                "limit :size offset :offset ";

        MapSqlParameterSource p = new MapSqlParameterSource();
        p.addValue("userId", userId);
        p.addValue("offset", offset);
        p.addValue("size", size);
        List<SupportVO> svos =  namedJdbc.query(sql,p,(rs,i) ->{
            SupportVO svo = new SupportVO();
            svo.setId(rs.getInt("id"));
            svo.setTitle(rs.getString("title"));
            svo.setLastMessage(rs.getString("last_message"));
            var lastAt = rs.getTimestamp("last_at");
            svo.setLastAt(lastAt == null? null:lastAt.toLocalDateTime());
            return svo;
        });
        return PageResult.<SupportVO>of(svos,total,page,size);

    }

    /**
     * 操作卡片完成后的收尾：只去掉助手消息 extra 里的卡片元数据（ui_action/approval），
     * 助手回复正文、用户消息、会话预览全部保留；跨用户/跨会话拒绝。
     */
    public boolean retireOperationCard(int conversationId, long messageId) {
        long userId = UserContext.requireUserId();
        return stripCardFromMessage(conversationId, userId, messageId);
    }

    /**
     * 审批卡片确认/取消完成后，按 extra.approval.id 找到原审批提示消息并只移除卡片元数据，
     * 保留该条 Agent 回复正文；PythonAgentStream 在 done 携带 approval_resolution 时调用。
     */
    public boolean removeApprovalCardMessage(int conversationId, long userId, String approvalId) {
        if (approvalId == null || approvalId.isBlank()) {
            return false;
        }
        List<Long> ids = jdbc.query(
                "SELECT m.id FROM agent_messages m JOIN agent_conversations c ON c.id = m.conversation_id " +
                        "WHERE m.conversation_id = ? AND c.user_id = ? " +
                        "AND JSON_UNQUOTE(JSON_EXTRACT(m.extra, '$.approval.id')) = ? " +
                        "ORDER BY m.id DESC LIMIT 1",
                (rs, i) -> rs.getLong("id"), conversationId, userId, approvalId);
        return !ids.isEmpty() && stripCardFromMessage(conversationId, userId, ids.get(0));
    }

    /**
     * 仅移除消息 extra 中的卡片字段，绝不删除消息行/正文；extra 移除后为空则置 NULL。
     */
    private boolean stripCardFromMessage(int conversationId, long userId, long messageId) {
        List<String> extras = jdbc.query(
                "SELECT CAST(m.extra AS CHAR) FROM agent_messages m JOIN agent_conversations c ON c.id = m.conversation_id " +
                        "WHERE m.id = ? AND m.conversation_id = ? AND c.user_id = ? AND m.role = 'assistant' " +
                        "AND JSON_CONTAINS_PATH(m.extra, 'one', '$.ui_action', '$.approval') = 1",
                (rs, i) -> rs.getString(1), messageId, conversationId, userId);
        if (extras.isEmpty()) {
            return false;
        }
        try {
            JsonNode root = JSON.readTree(extras.get(0));
            if (!(root instanceof ObjectNode extraNode)) {
                return false;
            }
            extraNode.remove("ui_action");
            extraNode.remove("approval");
            if (extraNode.isEmpty()) {
                jdbc.update("UPDATE agent_messages SET extra = NULL WHERE id = ?", messageId);
            } else {
                jdbc.update("UPDATE agent_messages SET extra = CAST(? AS JSON) WHERE id = ?",
                        JSON.writeValueAsString(extraNode), messageId);
            }
            return true;
        } catch (Exception e) {
            log.warn("stripCardFromMessage 失败 conversationId={} messageId={}: {}",
                    conversationId, messageId, e.toString());
            return false;
        }
    }

    /** 查询会话归属用户 ID；会话不存在返回 null（供内部接口纵深校验使用）。 */
    public Long findConversationOwner(int conversationId) {
        List<Long> owners = jdbc.query(
                "SELECT user_id FROM agent_conversations WHERE id = ?",
                (rs, i) -> rs.getLong("user_id"),
                conversationId);
        return owners.isEmpty() ? null : owners.getFirst();
    }

    public SliceResult<MessageVO> getMessages(int conversationId, int limit, Long cursor) {
        StringBuilder sql = new StringBuilder(MESSAGE_SQL +
                " where conversation_id = :conversationId " );
        MapSqlParameterSource p = new MapSqlParameterSource();
        if(cursor!=null){
            sql.append(" and id < :cursor ");
            p.addValue("cursor", cursor);
        }
        sql.append("order by id desc " +
                        "limit :limit ");

        p.addValue("conversationId", conversationId);
        p.addValue("limit", limit+1);
        List<MessageVO> messages = namedJdbc.query(sql.toString(), p, MESSAGE_MAPPER);
        boolean hasMore = messages.size() > limit;
        if(hasMore){
            messages.removeLast();
        }
        Collections.reverse(messages);
        /* 空会话/查不到更早消息时没有游标：对空列表 getLast() 会抛 NoSuchElementException，直接拖垮整轮对话 */
        Long nextCursor = messages.isEmpty() ? null : (long) messages.getLast().getId();

        //int  nextCursor = messages.getLast().getId();
        log.info("messages{}",messages);
        log.info("nextCursor:{}",nextCursor);
        return SliceResult.<MessageVO>of(messages,hasMore,  nextCursor);
    }

    public record Turn(MessageVO userMessage, MessageVO reply, boolean created,
                       Long taskId, String leaseToken, boolean recover) {
        /** 兼容旧调用/旧测试：不带任务租约的轮次。 */
        public Turn(MessageVO userMessage, MessageVO reply, boolean created) {
            this(userMessage, reply, created, null, null, false);
        }

        public boolean hasLease() {
            return taskId != null && leaseToken != null;
        }
    }

    private void lockOwnedConversation(int conversationId) {
        var owned = jdbc.queryForList("SELECT id FROM agent_conversations WHERE id = ? AND user_id = ? FOR UPDATE",
                Long.class, conversationId, UserContext.requireUserId());
        if (owned.isEmpty()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "会话不存在");
        }
    }

    private AgentTurnTask findTaskByUserMessage(long userMessageId, boolean forUpdate) {
        String sql = "SELECT " + TASK_COLUMNS + " FROM agent_turn_tasks WHERE user_message_id = ?"
                + (forUpdate ? " FOR UPDATE" : "");
        List<AgentTurnTask> rows = jdbc.query(sql, TASK_MAPPER, userMessageId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private AgentTurnTask findActiveTask(int conversationId, boolean forUpdate) {
        String sql = "SELECT " + TASK_COLUMNS + " FROM agent_turn_tasks " +
                "WHERE conversation_id = ? AND status IN ('PENDING','PROCESSING') ORDER BY id LIMIT 1"
                + (forUpdate ? " FOR UPDATE" : "");
        List<AgentTurnTask> rows = jdbc.query(sql, TASK_MAPPER, conversationId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private AgentTurnTask createTask(int conversationId, int userMessageId, long userId, String content,
                                     String approvalId, String approvalActionId) {
        jdbc.update("INSERT INTO agent_turn_tasks " +
                        "(conversation_id, user_message_id, user_id, content, status, approval_id, approval_action_id) " +
                        "VALUES (?, ?, ?, ?, 'PENDING', ?, ?)",
                conversationId, userMessageId, userId, content, approvalId, approvalActionId);
        AgentTurnTask task = findTaskByUserMessage(userMessageId, true);
        if (task == null) {
            throw new IllegalStateException("客服任务创建失败");
        }
        return task;
    }

    private String tryClaimTask(long taskId) {
        String token = UUID.randomUUID().toString();
        int leaseSeconds = Math.max(10, taskLeaseSeconds);
        int rows = jdbc.update("UPDATE agent_turn_tasks SET status = 'PROCESSING', lease_owner = ?, " +
                        "lease_token = ?, lease_expires_at = DATE_ADD(NOW(3), INTERVAL " + leaseSeconds + " SECOND), " +
                        "attempt_count = attempt_count + 1, updated_at = NOW(3) " +
                        "WHERE id = ? AND (status IN ('PENDING','FAILED') " +
                        "OR (status = 'PROCESSING' AND (lease_expires_at IS NULL OR lease_expires_at < NOW(3))))",
                leaseOwner, token, taskId);
        return rows == 1 ? token : null;
    }

    private void markTaskCompleted(long taskId, String status) {
        jdbc.update("UPDATE agent_turn_tasks SET status = ?, completed_at = NOW(3), lease_token = NULL, " +
                        "lease_expires_at = NULL, updated_at = NOW(3) WHERE id = ?",
                status, taskId);
    }

    private boolean hasPendingApproval(int conversationId, long userId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_messages m JOIN agent_conversations c ON c.id = m.conversation_id " +
                        "WHERE m.conversation_id = ? AND c.user_id = ? AND m.role = 'assistant' " +
                        "AND JSON_CONTAINS_PATH(m.extra, 'one', '$.approval') = 1 " +
                        "AND JSON_UNQUOTE(JSON_EXTRACT(m.extra, '$.approval.status')) = 'pending'",
                Long.class, conversationId, userId);
        return count != null && count > 0;
    }

    private record ApprovalBinding(String approvalId, String actionId) {
    }

    private boolean isApprovalDecisionText(String content) {
        String t = content == null ? "" : content.trim().toLowerCase();
        if (t.isEmpty()) {
            return false;
        }
        for (String w : List.of("取消", "不要", "不用", "算了", "拒绝", "不同意", "不可以", "不行", "不确认", "别执行", "no", "stop", "cancel")) {
            if (t.contains(w)) {
                return true;
            }
        }
        for (String w : List.of("确认", "同意", "可以", "继续", "执行", "好的", "好", "是", "yes", "ok")) {
            if (t.contains(w)) {
                return true;
            }
        }
        return false;
    }

    private boolean isApprovedText(String content) {
        String t = content == null ? "" : content.trim().toLowerCase();
        for (String w : List.of("取消", "不要", "不用", "算了", "拒绝", "不同意", "不可以", "不行", "不确认", "别执行", "no", "stop", "cancel")) {
            if (t.contains(w)) {
                return false;
            }
        }
        for (String w : List.of("确认", "同意", "可以", "继续", "执行", "好的", "好", "是", "yes", "ok")) {
            if (t.contains(w)) {
                return true;
            }
        }
        return false;
    }

    /**
     * HITL 绑定：只有仍处于 pending、未过期且 action_id 明确的审批卡片才能被确认/取消；
     * 同一卡片在事务内立即标记为 approved/rejected，重复提交（不同幂等键）会被拒绝。
     */
    private ApprovalBinding bindApproval(int conversationId, long userId, String approvalId, String content) {
        if (!isApprovalDecisionText(content)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "请使用确认卡片提交“确认执行/取消”");
        }
        int ttlSeconds = Math.max(30, approvalTtlSeconds);
        List<Object[]> extras = jdbc.query(
                "SELECT m.id, CAST(m.extra AS CHAR) FROM agent_messages m JOIN agent_conversations c ON c.id = m.conversation_id " +
                        "WHERE m.conversation_id = ? AND c.user_id = ? AND m.role = 'assistant' " +
                        "AND JSON_UNQUOTE(JSON_EXTRACT(m.extra, '$.approval.id')) = ? " +
                        "AND JSON_UNQUOTE(JSON_EXTRACT(m.extra, '$.approval.status')) = 'pending' " +
                        "AND m.created_at >= DATE_SUB(NOW(), INTERVAL " + ttlSeconds + " SECOND) " +
                        "ORDER BY m.id DESC LIMIT 1 FOR UPDATE",
                (rs, i) -> new Object[]{rs.getLong("id"), rs.getString(2)}, conversationId, userId, approvalId);
        if (extras.isEmpty()) {
            List<String> statuses = jdbc.query(
                    "SELECT JSON_UNQUOTE(JSON_EXTRACT(m.extra, '$.approval.status')) " +
                            "FROM agent_messages m JOIN agent_conversations c ON c.id = m.conversation_id " +
                            "WHERE m.conversation_id = ? AND c.user_id = ? AND m.role = 'assistant' " +
                            "AND JSON_UNQUOTE(JSON_EXTRACT(m.extra, '$.approval.id')) = ? " +
                            "ORDER BY m.id DESC LIMIT 1",
                    (rs, i) -> rs.getString(1), conversationId, userId, approvalId);
            if (!statuses.isEmpty()) {
                String status = statuses.getFirst();
                if (status != null && !"pending".equalsIgnoreCase(status)) {
                    throw new BizException(ErrorCode.COMMON_ERROR, "该确认已处理，请勿重复提交");
                }
                throw new BizException(ErrorCode.COMMON_ERROR, "该确认已过期，请重新发起操作");
            }
            throw new BizException(ErrorCode.COMMON_ERROR, "确认卡片不存在或无权操作");
        }
        try {
            long messageId = (Long) extras.getFirst()[0];
            JsonNode root = JSON.readTree((String) extras.getFirst()[1]);
            if (!(root instanceof ObjectNode extraNode) || !(extraNode.get("approval") instanceof ObjectNode approvalNode)) {
                throw new BizException(ErrorCode.COMMON_ERROR, "确认卡片数据异常");
            }
            String actionId = approvalNode.path("action_id").asText("");
            if (actionId.isBlank()) {
                throw new BizException(ErrorCode.COMMON_ERROR, "确认卡片缺少唯一操作 id");
            }
            boolean approved = isApprovedText(content);
            approvalNode.put("status", approved ? "approved" : "rejected");
            approvalNode.put("decision", content == null ? "" : content.trim());
            approvalNode.put("resolvedAt", LocalDateTime.now().toString());
            jdbc.update("UPDATE agent_messages SET extra = CAST(? AS JSON) WHERE id = ?",
                    JSON.writeValueAsString(extraNode), messageId);
            return new ApprovalBinding(approvalId, actionId);
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException(ErrorCode.COMMON_ERROR, "确认卡片处理失败");
        }
    }

    // 仅在读写消息时锁住会话；任务在同一事务内创建并领取租约，提交后才调用 Agent。
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Turn beginTurn(int conversationId, String content, String key) {
        return beginTurn(conversationId, content, key, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Turn beginTurn(int conversationId, String content, String key, String approvalId) {
        lockOwnedConversation(conversationId);
        long userId = UserContext.requireUserId();
        if (key != null && !key.isBlank()) {
            if (key.length() > 128) {
                throw new BizException(ErrorCode.COMMON_ERROR, "消息标识过长");
            }
            var previous = jdbc.query(MESSAGE_SQL + " WHERE conversation_id = ? AND role = 'user' " +
                    "AND BINARY JSON_UNQUOTE(JSON_EXTRACT(extra, '$.clientMessageId')) = BINARY ?",
                    MESSAGE_MAPPER, conversationId, key);
            if (!previous.isEmpty()) {
                MessageVO user = previous.getFirst();
                if (!Objects.equals(user.getContent(), content)) {
                    throw new BizException(ErrorCode.COMMON_ERROR, "该消息标识已用于其他内容");
                }
                JsonNode extra = user.getExtra();
                JsonNode replyId = extra == null ? null : extra.get("replyId");
                MessageVO reply = replyId == null ? null : jdbc.queryForObject(
                        MESSAGE_SQL + " WHERE conversation_id = ? AND id = ? AND role = 'assistant'",
                        MESSAGE_MAPPER, conversationId, replyId.asLong());
                AgentTurnTask task = findTaskByUserMessage(user.getId(), true);
                if (reply != null) {
                    if (task != null && !"SUCCEEDED".equals(task.status()) && !"NEEDS_REVIEW".equals(task.status())) {
                        markTaskCompleted(task.id(), "SUCCEEDED");
                    }
                    return new Turn(user, reply, false, task == null ? null : task.id(), null, false);
                }
                if (task == null) {
                    // 兼容升级前已落库但未生成任务的旧消息；仅允许在会话没有其他活动任务时恢复。
                    AgentTurnTask active = findActiveTask(conversationId, true);
                    if (active != null && active.userMessageId() != user.getId()) {
                        throw new BizException(ErrorCode.COMMON_ERROR, "当前会话有消息正在处理，请稍后再试");
                    }
                    task = createTask(conversationId, user.getId(), userId, user.getContent(), null, null);
                }
                String token = tryClaimTask(task.id());
                return new Turn(user, null, false, task.id(), token, token != null);
            }
        }

        // 新消息：同一会话同时只允许一个 PENDING/PROCESSING 任务，防止确认与取消并发竞争。
        AgentTurnTask active = findActiveTask(conversationId, true);
        if (active != null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "当前会话有消息正在处理，请稍后再试");
        }
        ApprovalBinding binding = null;
        if (approvalId != null && !approvalId.isBlank()) {
            binding = bindApproval(conversationId, userId, approvalId.trim(), content);
        } else if (hasPendingApproval(conversationId, userId) && isApprovalDecisionText(content)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "请点击确认卡片提交操作，避免重复确认");
        }

        MessageVO user;
        if (key == null || key.isBlank()) {
            user = sendMessage(conversationId, content, "user");
        } else {
            String extra = JSON.createObjectNode().put("clientMessageId", key).toString();
            user = saveMessage(conversationId, content, "user", extra);
        }
        AgentTurnTask task = createTask(conversationId, user.getId(), userId, content,
                binding == null ? null : binding.approvalId(),
                binding == null ? null : binding.actionId());
        String token = tryClaimTask(task.id());
        if (token == null) {
            throw new IllegalStateException("客服任务领取失败");
        }
        return new Turn(user, null, true, task.id(), token, false);
    }

    @Transactional
    public MessageVO completeTurn(int conversationId, int userMessageId, String content, String extraJson) {
        lockOwnedConversation(conversationId);
        MessageVO reply = insertReply(conversationId, content, "assistant", extraJson);
        int updated = jdbc.update("UPDATE agent_messages SET extra = JSON_SET(extra, '$.replyId', ?) " +
                        "WHERE conversation_id = ? AND id = ? AND role = 'user' " +
                        "AND JSON_EXTRACT(extra, '$.replyId') IS NULL",
                reply.getId(), conversationId, userMessageId);
        if (updated != 1) {
            throw new IllegalStateException("无法关联客服回复");
        }
        return reply;
    }

    /**
     * 带任务租约的回复落库：租约失效（旧 worker 被新实例接管）时拒绝写回复，避免双写/覆盖。
     */
    @Transactional
    public MessageVO completeTurn(int conversationId, int userMessageId, String content, String extraJson,
                                  Long taskId, String leaseToken) {
        return completeTaskTurn(conversationId, userMessageId, content, extraJson,
                taskId, leaseToken, "SUCCEEDED", null);
    }

    @Transactional
    public MessageVO completeTaskTurn(int conversationId, int userMessageId, String content, String extraJson,
                                      Long taskId, String leaseToken, String finalStatus, String lastError) {
        lockOwnedConversation(conversationId);
        if (taskId != null && leaseToken != null) {
            List<AgentTurnTask> tasks = jdbc.query(
                    "SELECT " + TASK_COLUMNS + " FROM agent_turn_tasks WHERE id = ? FOR UPDATE",
                    TASK_MAPPER, taskId);
            AgentTurnTask task = tasks.isEmpty() ? null : tasks.getFirst();
            if (task == null || !"PROCESSING".equals(task.status())
                    || !leaseToken.equals(task.leaseToken())
                    || task.userMessageId() != userMessageId) {
                throw new IllegalStateException("客服任务租约已失效");
            }
        }
        MessageVO reply = insertReply(conversationId, content, "assistant", extraJson);
        int updated = jdbc.update("UPDATE agent_messages SET extra = JSON_SET(extra, '$.replyId', ?) " +
                        "WHERE conversation_id = ? AND id = ? AND role = 'user' " +
                        "AND JSON_EXTRACT(extra, '$.replyId') IS NULL",
                reply.getId(), conversationId, userMessageId);
        if (updated != 1) {
            throw new IllegalStateException("无法关联客服回复");
        }
        if (taskId != null && leaseToken != null) {
            int rows = jdbc.update("UPDATE agent_turn_tasks SET status = ?, completed_at = NOW(3), " +
                            "lease_token = NULL, lease_expires_at = NULL, last_error = ?, updated_at = NOW(3) " +
                            "WHERE id = ? AND lease_token = ? AND status = 'PROCESSING'",
                    finalStatus == null ? "SUCCEEDED" : finalStatus, truncateError(lastError), taskId, leaseToken);
            if (rows != 1) {
                throw new IllegalStateException("客服任务完成状态更新失败");
            }
        }
        return reply;
    }

    private String truncateError(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= 512 ? error : error.substring(0, 512);
    }

    /** 流式执行期间续租；返回 false 表示租约已被接管。 */
    public boolean renewTaskLease(long taskId, String leaseToken) {
        if (leaseToken == null || leaseToken.isBlank()) {
            return false;
        }
        int leaseSeconds = Math.max(10, taskLeaseSeconds);
        return jdbc.update("UPDATE agent_turn_tasks SET lease_expires_at = DATE_ADD(NOW(3), INTERVAL " +
                        leaseSeconds + " SECOND), updated_at = NOW(3) " +
                        "WHERE id = ? AND lease_token = ? AND status = 'PROCESSING'",
                taskId, leaseToken) == 1;
    }

    /** 记录 Agent 已进入写阶段；恢复任务看到此标记时不会盲目重跑写操作。 */
    public boolean markTaskWriteStarted(long taskId, String leaseToken, String action, String actionId) {
        if (leaseToken == null || leaseToken.isBlank()) {
            return false;
        }
        return jdbc.update("UPDATE agent_turn_tasks SET write_started = 1, write_action = ?, write_action_id = ?, " +
                        "updated_at = NOW(3) WHERE id = ? AND lease_token = ? AND status = 'PROCESSING'",
                action, actionId, taskId, leaseToken) == 1;
    }

    /** 扫描超时/孤儿任务（PENDING 超时或 PROCESSING 租约过期）。 */
    public List<AgentTurnTask> findRecoverableTasks(int limit, int pendingGraceSeconds) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int grace = Math.max(1, pendingGraceSeconds);
        return jdbc.query("SELECT " + TASK_COLUMNS + " FROM agent_turn_tasks " +
                        "WHERE (status = 'PENDING' AND updated_at < DATE_SUB(NOW(3), INTERVAL " + grace + " SECOND)) " +
                        "OR (status = 'PROCESSING' AND (lease_expires_at IS NULL OR lease_expires_at < NOW(3))) " +
                        "ORDER BY id LIMIT " + safeLimit,
                TASK_MAPPER);
    }

    /**
     * 扫描器领取超时任务（租约令牌 fencing）；领取条件与查询条件一致，多实例只有一个成功。
     * 返回新租约令牌，失败返回 null。
     */
    public String claimRecoverableTask(long taskId, int pendingGraceSeconds) {
        int leaseSeconds = Math.max(10, taskLeaseSeconds);
        int grace = Math.max(1, pendingGraceSeconds);
        String token = UUID.randomUUID().toString();
        int rows = jdbc.update("UPDATE agent_turn_tasks SET status = 'PROCESSING', lease_owner = ?, lease_token = ?, " +
                        "lease_expires_at = DATE_ADD(NOW(3), INTERVAL " + leaseSeconds + " SECOND), " +
                        "attempt_count = attempt_count + 1, updated_at = NOW(3) " +
                        "WHERE id = ? AND ((status = 'PENDING' AND updated_at < DATE_SUB(NOW(3), INTERVAL " + grace + " SECOND)) " +
                        "OR (status = 'PROCESSING' AND (lease_expires_at IS NULL OR lease_expires_at < NOW(3))))",
                leaseOwner, token, taskId);
        return rows == 1 ? token : null;
    }

    public AgentTurnTask getTask(long taskId) {
        List<AgentTurnTask> rows = jdbc.query("SELECT " + TASK_COLUMNS + " FROM agent_turn_tasks WHERE id = ?",
                TASK_MAPPER, taskId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /*
    *把用户消息落库，返回落库后的消息（带真实 id 与时间，前端用它替换本地临时消息）
     */
    public MessageVO sendMessage(int conversationId, String message, String role) {
        return saveMessage(conversationId, message, role, null);
    }

    /*
    *把助手回复落库，返回落库后的消息
     */
    public MessageVO insertReply(int conversationId, String content, String role) {
        return saveMessage(conversationId, content, role, null);
    }

    /*
    *把助手回复和扩展元数据（如 extra.ui_action）一起落库，供刷新/历史继续渲染操作入口
     */
    public MessageVO insertReply(int conversationId, String content, String role, String extraJson) {
        return saveMessage(conversationId, content, role, extraJson);
    }

    /*
    *消息落库并更新会话摘要：用户消息和助手回复共用
     */
    private MessageVO saveMessage(int conversationId, String content, String role, String extraJson) {
        MessageVO vo = insertMessage(conversationId, role, content, extraJson);
        touchConversation(conversationId, content);
        return vo;
    }

    /*
    *插入一条消息并查回完整行：insert 只返回影响行数，前端要的是 id 和时间
     */
    private MessageVO insertMessage(int conversationId, String role, String content, String extraJson) {
        String sql = "insert into agent_messages (conversation_id,role,content,token_count,extra) values " +
                "(:conversationId,:role,:content,:tokenCount, CAST(:extra AS JSON))";
        MapSqlParameterSource p = new MapSqlParameterSource();
        p.addValue("conversationId", conversationId);
        p.addValue("role", role);
        p.addValue("content", content);
        // token 计数改由 Python Agent 负责，这里仅存字符数占位
        p.addValue("tokenCount", content == null ? 0 : content.length());
        p.addValue("extra", extraJson, Types.VARCHAR);

        KeyHolder keyHolder = new GeneratedKeyHolder();
        namedJdbc.update(sql, p, keyHolder);
        long messageId = Objects.requireNonNull(keyHolder.getKey(), "消息落库失败").longValue();
        UserContext.setCurrentMessageId(messageId);
        return jdbc.queryForObject(MESSAGE_SQL + " where id = ?", MESSAGE_MAPPER, messageId);
    }

    /*
    *更新会话摘要：最后一条消息、最后活跃时间、消息条数
    *message_count 必须自增，不能写成 token 数
     */
    private void touchConversation(int conversationId, String lastMessage) {
        //截取lastmessage，防止太长
        lastMessage = lastMessage.length() > LASTMESSAGE_LENGTH ? lastMessage.substring(0, LASTMESSAGE_LENGTH) : lastMessage;
        long userId = UserContext.getUserId();
        String sql = "update agent_conversations set last_message = :lastMessage," +
                " last_at = now(), message_count = message_count + 1 " +
                "where id = :id and user_id = :userId ";
        MapSqlParameterSource p = new MapSqlParameterSource();
        p.addValue("lastMessage", lastMessage);
        p.addValue("id", conversationId);
        p.addValue("userId", userId);
        namedJdbc.update(sql, p);
    }

    /*
    *获取上下文并注入
    *
     */
    public List<AgentContext> getAgentContexts(int conversationId, Long currentMessageId) {
        String sql = "select role,content,created_at from agent_messages where conversation_id = :conversationId " +
                "and id < :currentMessageId " +
                "order by created_at ";
        MapSqlParameterSource p = new MapSqlParameterSource();
        p.addValue("conversationId", conversationId);
        p.addValue("currentMessageId", currentMessageId);
        return namedJdbc.query(sql, p, (rs, i) -> {
            AgentContext ac = new AgentContext();
            ac.setRole(rs.getString("role"));
            ac.setContent(rs.getString("content"));
            return ac;
        });
    }
}
