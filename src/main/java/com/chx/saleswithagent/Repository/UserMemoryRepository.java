package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.VO.UserMemoryVO;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.Collections;
import java.util.List;

/**
 * 用户语义记忆元数据仓储（MySQL 权威；Milvus 索引以本表 id 为准）。
 */
@Repository
public class UserMemoryRepository {

    private static final RowMapper<UserMemoryVO> MAPPER = (rs, i) -> {
        UserMemoryVO vo = new UserMemoryVO();
        vo.setId(rs.getLong("id"));
        vo.setUserId(rs.getLong("user_id"));
        vo.setMemoryType(rs.getString("memory_type"));
        vo.setContent(rs.getString("content"));
        vo.setSourceId(rs.getString("source_id"));
        long conv = rs.getLong("source_conversation_id");
        vo.setSourceConversationId(rs.wasNull() ? null : conv);
        long turn = rs.getLong("source_turn_id");
        vo.setSourceTurnId(rs.wasNull() ? null : turn);
        vo.setStatus(rs.getString("status"));
        var ts = rs.getTimestamp("created_at");
        vo.setCreatedAt(ts == null ? null : ts.toLocalDateTime());
        return vo;
    };

    private final JdbcTemplate jdbc;

    public UserMemoryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 按 (user_id, source_id) 幂等保存；重复来源返回已有记录。 */
    public UserMemoryVO saveIfAbsent(long userId, String memoryType, String content, String contentHash,
                                     String sourceId, Long sourceConversationId, Long sourceTurnId) {
        jdbc.update(
                "INSERT IGNORE INTO user_memory " +
                        "(user_id, memory_type, content, content_hash, source_id, source_conversation_id, source_turn_id, status) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, 'ACTIVE')",
                userId, memoryType, content, contentHash, sourceId, sourceConversationId, sourceTurnId);
        List<UserMemoryVO> rows = jdbc.query(
                "SELECT id, user_id, memory_type, content, source_id, source_conversation_id, source_turn_id, status, created_at " +
                        "FROM user_memory WHERE user_id = ? AND source_id = ?",
                MAPPER, userId, sourceId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** 语义召回候选 id 校验：仅返回当前用户 ACTIVE 记忆。 */
    public List<UserMemoryVO> findActiveByIds(long userId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<Long> clean = ids.stream().filter(id -> id != null && id > 0).distinct().limit(50).toList();
        if (clean.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", Collections.nCopies(clean.size(), "?"));
        Object[] args = new Object[clean.size() + 1];
        args[0] = userId;
        for (int i = 0; i < clean.size(); i++) {
            args[i + 1] = clean.get(i);
        }
        return jdbc.query(
                "SELECT id, user_id, memory_type, content, source_id, source_conversation_id, source_turn_id, status, created_at " +
                        "FROM user_memory WHERE user_id = ? AND status = 'ACTIVE' AND id IN (" + placeholders + ")",
                MAPPER, args);
    }

    public List<UserMemoryVO> findActiveByUser(long userId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        return jdbc.query(
                "SELECT id, user_id, memory_type, content, source_id, source_conversation_id, source_turn_id, status, created_at " +
                        "FROM user_memory WHERE user_id = ? AND status = 'ACTIVE' ORDER BY created_at DESC, id DESC LIMIT ?",
                MAPPER, userId, safeLimit);
    }
}
