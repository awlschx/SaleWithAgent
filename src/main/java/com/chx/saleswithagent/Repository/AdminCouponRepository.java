package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.VO.AdminCouponVO;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

/** 商城后台优惠券模板 CRUD */
@Repository
public class AdminCouponRepository {

    private final JdbcTemplate jdbc;

    public AdminCouponRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long count(String keyword, Integer status) {
        List<Object> args = new ArrayList<>();
        String where = where(keyword, status, args);
        Long value = jdbc.queryForObject("SELECT COUNT(*) FROM coupon_templates" + where, Long.class, args.toArray());
        return value == null ? 0 : value;
    }

    public List<AdminCouponVO> list(String keyword, Integer status, int offset, int limit) {
        List<Object> args = new ArrayList<>();
        String where = where(keyword, status, args);
        args.add(Math.max(1, limit));
        args.add(Math.max(0, offset));
        return jdbc.query(
                "SELECT id, title, min_amount, off_amount, category, valid_days, total_stock, " +
                        "claimed_count, status, created_at FROM coupon_templates" + where +
                        " ORDER BY id DESC LIMIT ? OFFSET ?",
                (rs, i) -> map(rs), args.toArray());
    }

    private String where(String keyword, Integer status, List<Object> args) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (status != null) {
            where.append(" AND status = ?");
            args.add(status);
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND (title LIKE ? OR category LIKE ?)");
            String like = "%" + keyword.trim() + "%";
            args.add(like);
            args.add(like);
        }
        return where.toString();
    }

    public AdminCouponVO findById(long id) {
        List<AdminCouponVO> list = jdbc.query(
                "SELECT id, title, min_amount, off_amount, category, valid_days, total_stock, " +
                        "claimed_count, status, created_at FROM coupon_templates WHERE id = ?",
                (rs, i) -> map(rs), id);
        return list.isEmpty() ? null : list.get(0);
    }

    public long insert(String title, BigDecimal minAmount, BigDecimal offAmount, String category,
                       int validDays, int totalStock, int status) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO coupon_templates " +
                            "(title, min_amount, off_amount, category, valid_days, total_stock, claimed_count, status) " +
                            "VALUES (?, ?, ?, ?, ?, ?, 0, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, title);
            ps.setBigDecimal(2, minAmount);
            ps.setBigDecimal(3, offAmount);
            ps.setString(4, category);
            ps.setInt(5, validDays);
            ps.setInt(6, totalStock);
            ps.setInt(7, status);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("coupon_templates 主键生成失败");
        }
        return key.longValue();
    }

    public int update(long id, String title, BigDecimal minAmount, BigDecimal offAmount, String category,
                      int validDays, int totalStock, int status) {
        return jdbc.update(
                "UPDATE coupon_templates SET title = ?, min_amount = ?, off_amount = ?, category = ?, " +
                        "valid_days = ?, total_stock = ?, status = ? WHERE id = ?",
                title, minAmount, offAmount, category, validDays, totalStock, status, id);
    }

    public int countUserCoupons(long templateId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_coupons WHERE template_id = ?", Integer.class, templateId);
        return count == null ? 0 : count;
    }

    public int delete(long id) {
        return jdbc.update("DELETE FROM coupon_templates WHERE id = ?", id);
    }

    private AdminCouponVO map(ResultSet rs) throws SQLException {
        AdminCouponVO vo = new AdminCouponVO();
        vo.setId(rs.getLong("id"));
        vo.setTitle(rs.getString("title"));
        vo.setMinAmount(rs.getBigDecimal("min_amount"));
        vo.setOffAmount(rs.getBigDecimal("off_amount"));
        vo.setCategory(rs.getString("category"));
        vo.setValidDays(rs.getInt("valid_days"));
        vo.setTotalStock(rs.getInt("total_stock"));
        vo.setClaimedCount(rs.getInt("claimed_count"));
        vo.setStatus(rs.getInt("status"));
        Timestamp created = rs.getTimestamp("created_at");
        vo.setCreatedAt(created == null ? null : created.toLocalDateTime());
        return vo;
    }
}
