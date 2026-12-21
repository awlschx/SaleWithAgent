package com.chx.saleswithagent.Repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 用户端秒杀活动/商品目录查询。
 *
 * 只读取活动、活动商品和商品基础信息；实时活动池库存由 SeckillCatalogService 从 Redis 补充。
 */
@Repository
public class SeckillCatalogRepository {

    private final JdbcTemplate jdbc;

    public SeckillCatalogRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record CatalogRow(long activityId,
                             String activityName,
                             LocalDateTime startAt,
                             LocalDateTime endAt,
                             int status,
                             int frozen,
                             long productId,
                             String productName,
                             String spec,
                             String category,
                             Integer hue,
                             String avatar,
                             BigDecimal seckillPrice,
                             BigDecimal originalPrice,
                             int perUserLimit) {
    }

    public List<CatalogRow> listOpenActivityProductRows() {
        String sql = "SELECT a.id AS activity_id, a.name AS activity_name, a.start_at, a.end_at, a.status, a.frozen, " +
                "ap.product_id, ap.seckill_price, ap.per_user_limit, " +
                "p.name AS product_name, p.spec, p.category, p.hue, p.avatar, p.original_price " +
                "FROM seckill_activity a " +
                "JOIN seckill_activity_product ap ON ap.activity_id = a.id " +
                "JOIN products p ON p.id = ap.product_id " +
                "WHERE a.status <> 2 AND a.end_at > NOW() " +
                "ORDER BY a.start_at, a.id, ap.product_id";
        return jdbc.query(sql, (rs, i) -> new CatalogRow(
                rs.getLong("activity_id"),
                rs.getString("activity_name"),
                toLocalDateTime(rs.getTimestamp("start_at")),
                toLocalDateTime(rs.getTimestamp("end_at")),
                rs.getInt("status"),
                rs.getInt("frozen"),
                rs.getLong("product_id"),
                rs.getString("product_name"),
                rs.getString("spec"),
                rs.getString("category"),
                (Integer) rs.getObject("hue", Integer.class),
                rs.getString("avatar"),
                rs.getBigDecimal("seckill_price"),
                rs.getBigDecimal("original_price"),
                rs.getInt("per_user_limit")));
    }

    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }
}
