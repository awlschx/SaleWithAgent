package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.Agent.AgentContext;
import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.SliceResult;
import com.chx.saleswithagent.VO.MessageVO;
import com.chx.saleswithagent.VO.SupportVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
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

import java.sql.Types;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

@Repository
@Slf4j
public class SupportRepository {

    private static final int  LASTMESSAGE_LENGTH = 20;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;

    public SupportRepository(JdbcTemplate jdbc, NamedParameterJdbcTemplate namedJdbc) {
        this.jdbc = jdbc;
        this.namedJdbc = namedJdbc;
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

    public PageResult<SupportVO> getConversations(int page, int size) {
        long userId = UserContext.getUserId();
        int offset = (page - 1)* size;
        String sql = "select id,title,last_message,last_at from agent_conversations where user_id = :userId " +
                "order by last_at desc ,id desc " +
                "limit :size offset :offset ";

        String countSql = "select count(*) from agent_conversations where user_id = ? ";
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
        long total = Objects.requireNonNullElse(
                jdbc.queryForObject(countSql,long.class, userId),0L
        );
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
