package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.VO.ReportVO;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;

/**
 * 举报中心落库：只负责 reports 表的新增与按主键回读。
 */
@Repository
public class ReportRepository {

    private final JdbcTemplate jdbc;

    public ReportRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long insert(long userId, String type, String target, String content) {
        String sql = "INSERT INTO reports (user_id, type, target, content, status) VALUES (?, ?, ?, ?, 0)";
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, userId);
            ps.setString(2, type);
            ps.setString(3, target);
            ps.setString(4, content);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("生成举报记录 ID 失败");
        }
        return key.longValue();
    }

    public ReportVO findById(long id) {
        String sql = "SELECT id, type, target, content, status, created_at FROM reports WHERE id = ?";
        List<ReportVO> rows = jdbc.query(sql, (rs, i) -> {
            ReportVO vo = new ReportVO();
            vo.setId(rs.getLong("id"));
            vo.setType(rs.getString("type"));
            vo.setTarget(rs.getString("target"));
            vo.setContent(rs.getString("content"));
            vo.setStatus(rs.getInt("status"));
            var createdAt = rs.getTimestamp("created_at");
            vo.setCreatedAt(createdAt == null ? null : createdAt.toLocalDateTime());
            return vo;
        }, id);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
