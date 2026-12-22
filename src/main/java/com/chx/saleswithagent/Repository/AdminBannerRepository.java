package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.VO.AdminBannerVO;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

/** 商城后台轮播图 CRUD */
@Repository
public class AdminBannerRepository {

    private final JdbcTemplate jdbc;

    public AdminBannerRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<AdminBannerVO> list() {
        return jdbc.query(
                "SELECT id, title, description, button_text, bg_color, link_type, link_target, sort, " +
                        "enabled, start_at, end_at, image, created_at, updated_at " +
                        "FROM banners ORDER BY sort ASC, id ASC",
                (rs, i) -> map(rs));
    }

    public AdminBannerVO findById(long id) {
        List<AdminBannerVO> list = jdbc.query(
                "SELECT id, title, description, button_text, bg_color, link_type, link_target, sort, " +
                        "enabled, start_at, end_at, image, created_at, updated_at " +
                        "FROM banners WHERE id = ?",
                (rs, i) -> map(rs), id);
        return list.isEmpty() ? null : list.get(0);
    }

    public long insert(AdminBannerVO b) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO banners (title, description, button_text, bg_color, link_type, link_target, " +
                            "sort, enabled, start_at, end_at, image) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, b.getTitle());
            ps.setString(2, b.getDescription());
            ps.setString(3, b.getButtonText());
            ps.setString(4, b.getBgColor());
            ps.setString(5, b.getLinkType());
            ps.setString(6, b.getLinkTarget());
            ps.setInt(7, b.getSort());
            ps.setInt(8, b.getEnabled());
            ps.setTimestamp(9, b.getStartAt() == null ? null : Timestamp.valueOf(b.getStartAt()));
            ps.setTimestamp(10, b.getEndAt() == null ? null : Timestamp.valueOf(b.getEndAt()));
            ps.setString(11, b.getImage());
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("banners 主键生成失败");
        }
        return key.longValue();
    }

    public int update(long id, AdminBannerVO b) {
        return jdbc.update(
                "UPDATE banners SET title = ?, description = ?, button_text = ?, bg_color = ?, link_type = ?, " +
                        "link_target = ?, sort = ?, enabled = ?, start_at = ?, end_at = ?, image = ? WHERE id = ?",
                b.getTitle(), b.getDescription(), b.getButtonText(), b.getBgColor(),
                b.getLinkType(), b.getLinkTarget(), b.getSort(), b.getEnabled(),
                b.getStartAt() == null ? null : Timestamp.valueOf(b.getStartAt()),
                b.getEndAt() == null ? null : Timestamp.valueOf(b.getEndAt()),
                b.getImage(), id);
    }

    public int delete(long id) {
        return jdbc.update("DELETE FROM banners WHERE id = ?", id);
    }

    private AdminBannerVO map(ResultSet rs) throws SQLException {
        AdminBannerVO vo = new AdminBannerVO();
        vo.setId(rs.getLong("id"));
        vo.setTitle(rs.getString("title"));
        vo.setDescription(rs.getString("description"));
        vo.setButtonText(rs.getString("button_text"));
        vo.setBgColor(rs.getString("bg_color"));
        vo.setLinkType(rs.getString("link_type"));
        vo.setLinkTarget(rs.getString("link_target"));
        vo.setSort(rs.getInt("sort"));
        vo.setEnabled(rs.getInt("enabled"));
        vo.setStartAt(toLocal(rs.getTimestamp("start_at")));
        vo.setEndAt(toLocal(rs.getTimestamp("end_at")));
        vo.setImage(rs.getString("image"));
        vo.setCreatedAt(toLocal(rs.getTimestamp("created_at")));
        vo.setUpdatedAt(toLocal(rs.getTimestamp("updated_at")));
        return vo;
    }

    private LocalDateTime toLocal(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }
}
