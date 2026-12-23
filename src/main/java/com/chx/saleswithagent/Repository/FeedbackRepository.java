package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.VO.FeedbackVO;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;

/**
 * 意见反馈落库：只负责 feedbacks 表的新增与按主键回读。
 */
@Repository
public class FeedbackRepository {

    private final JdbcTemplate jdbc;

    public FeedbackRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long insert(long userId, String type, String content, String contact) {
        String sql = "INSERT INTO feedbacks (user_id, type, content, contact, status) VALUES (?, ?, ?, ?, 0)";
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, userId);
            ps.setString(2, type);
            ps.setString(3, content);
            ps.setString(4, contact);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("生成反馈记录 ID 失败");
        }
        return key.longValue();
    }

    public FeedbackVO findById(long id) {
        String sql = "SELECT id, type, content, contact, status, created_at FROM feedbacks WHERE id = ?";
        List<FeedbackVO> rows = jdbc.query(sql, (rs, i) -> {
            FeedbackVO vo = new FeedbackVO();
            vo.setId(rs.getLong("id"));
            vo.setType(rs.getString("type"));
            vo.setContent(rs.getString("content"));
            vo.setContact(rs.getString("contact"));
            vo.setStatus(rs.getInt("status"));
            var createdAt = rs.getTimestamp("created_at");
            vo.setCreatedAt(createdAt == null ? null : createdAt.toLocalDateTime());
            return vo;
        }, id);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
