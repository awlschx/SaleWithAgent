package com.chx.saleswithagent.Repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 秒杀管理接口的数据访问：活动创建、库存调整、冻结/解冻、管理审计。
 *
 * 订单/资格/台账的复用逻辑仍走现有 SeckillReleaseRepository / SeckillOrderRepository，
 * 这里只补齐管理操作需要的活动、活动商品、商品库存行锁与审计。
 */
@Repository
public class SeckillAdminRepository {

    private final JdbcTemplate jdbc;

    public SeckillAdminRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record AuditRow(long id,
                           long activityId,
                           String action,
                           long operatorId,
                           String requestId) {
    }

    public record ActivityAdminRow(long id,
                                   String name,
                                   int status,
                                   int frozen,
                                   LocalDateTime startAt,
                                   LocalDateTime endAt) {
    }

    public record ActivityProductAdminRow(long productId,
                                          BigDecimal seckillPrice,
                                          int carveStock,
                                          int perUserLimit,
                                          String productName,
                                          String productSpec,
                                          Integer productStock) {
    }

    public record ProductStockRow(long id, String name, int stock) {
    }

    public AuditRow findAuditByRequestId(String requestId) {
        List<AuditRow> list = jdbc.query(
                "SELECT id, activity_id, action, operator_id, request_id " +
                        "FROM seckill_admin_audit WHERE request_id = ?",
                (rs, i) -> new AuditRow(
                        rs.getLong("id"),
                        rs.getLong("activity_id"),
                        rs.getString("action"),
                        rs.getLong("operator_id"),
                        rs.getString("request_id")),
                requestId);
        return list.isEmpty() ? null : list.get(0);
    }

    public void insertAudit(long activityId,
                            String action,
                            long operatorId,
                            String requestId,
                            String payloadJson) {
        jdbc.update(
                "INSERT INTO seckill_admin_audit " +
                        "(activity_id, action, operator_id, request_id, payload) VALUES (?, ?, ?, ?, ?)",
                activityId, action, operatorId, requestId, payloadJson);
    }

    public long insertActivity(String name,
                               LocalDateTime startAt,
                               LocalDateTime endAt,
                               int status,
                               int frozen) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO seckill_activity (name, start_at, end_at, status, frozen) VALUES (?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, name);
            ps.setTimestamp(2, Timestamp.valueOf(startAt));
            ps.setTimestamp(3, Timestamp.valueOf(endAt));
            ps.setInt(4, status);
            ps.setInt(5, frozen);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("seckill_activity 主键生成失败");
        }
        return key.longValue();
    }

    public ActivityAdminRow findActivity(long activityId) {
        return findActivity(activityId, false);
    }

    public ActivityAdminRow lockActivity(long activityId) {
        return findActivity(activityId, true);
    }

    private ActivityAdminRow findActivity(long activityId, boolean forUpdate) {
        String sql = "SELECT id, name, status, frozen, start_at, end_at FROM seckill_activity WHERE id = ?"
                + (forUpdate ? " FOR UPDATE" : "");
        List<ActivityAdminRow> list = jdbc.query(sql, (rs, i) -> new ActivityAdminRow(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getInt("status"),
                rs.getInt("frozen"),
                toLocalDateTime(rs.getTimestamp("start_at")),
                toLocalDateTime(rs.getTimestamp("end_at"))), activityId);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<ActivityProductAdminRow> findActivityProducts(long activityId) {
        return jdbc.query(
                "SELECT ap.product_id, ap.seckill_price, ap.carve_stock, ap.per_user_limit, " +
                        "p.name AS product_name, p.spec AS product_spec, p.stock AS product_stock " +
                        "FROM seckill_activity_product ap " +
                        "LEFT JOIN products p ON p.id = ap.product_id " +
                        "WHERE ap.activity_id = ? ORDER BY ap.product_id",
                (rs, i) -> mapActivityProduct(rs), activityId);
    }

    public ActivityProductAdminRow lockActivityProduct(long activityId, long productId) {
        List<ActivityProductAdminRow> list = jdbc.query(
                "SELECT product_id, seckill_price, carve_stock, per_user_limit " +
                        "FROM seckill_activity_product WHERE activity_id = ? AND product_id = ? FOR UPDATE",
                (rs, i) -> new ActivityProductAdminRow(
                        rs.getLong("product_id"),
                        rs.getBigDecimal("seckill_price"),
                        rs.getInt("carve_stock"),
                        rs.getInt("per_user_limit"),
                        null, null, null), activityId, productId);
        return list.isEmpty() ? null : list.get(0);
    }

    private ActivityProductAdminRow mapActivityProduct(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ActivityProductAdminRow(
                rs.getLong("product_id"),
                rs.getBigDecimal("seckill_price"),
                rs.getInt("carve_stock"),
                rs.getInt("per_user_limit"),
                rs.getString("product_name"),
                rs.getString("product_spec"),
                (Integer) rs.getObject("product_stock", Integer.class));
    }

    /** 管理端活动列表页：按状态/名称筛选，倒序分页。所有参数使用占位符，status/keyword 可空。 */
    public long countActivities(Integer status, String keyword) {
        List<Object> args = new ArrayList<>();
        String where = buildActivityWhere(status, keyword, args);
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM seckill_activity" + where, Long.class, args.toArray());
        return count == null ? 0 : count;
    }

    public List<Long> findActivityIds(Integer status, String keyword, int offset, int limit) {
        List<Object> args = new ArrayList<>();
        String where = buildActivityWhere(status, keyword, args);
        args.add(Math.max(1, limit));
        args.add(Math.max(0, offset));
        return jdbc.query("SELECT id FROM seckill_activity" + where + " ORDER BY id DESC LIMIT ? OFFSET ?",
                (rs, i) -> rs.getLong(1), args.toArray());
    }

    private String buildActivityWhere(Integer status, String keyword, List<Object> args) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (status != null) {
            where.append(" AND status = ?");
            args.add(status);
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND name LIKE ?");
            args.add("%" + keyword.trim() + "%");
        }
        return where.toString();
    }

    public ProductStockRow lockProduct(long productId) {
        List<ProductStockRow> list = jdbc.query(
                "SELECT id, name, stock FROM products WHERE id = ? FOR UPDATE",
                (rs, i) -> new ProductStockRow(
                        rs.getLong("id"), rs.getString("name"), rs.getInt("stock")), productId);
        return list.isEmpty() ? null : list.get(0);
    }

    public int deductProductStock(long productId, int quantity) {
        return jdbc.update(
                "UPDATE products SET stock = stock - ? WHERE id = ? AND stock >= ?",
                quantity, productId, quantity);
    }

    public int addProductStock(long productId, int quantity) {
        return jdbc.update("UPDATE products SET stock = stock + ? WHERE id = ?", quantity, productId);
    }

    public void insertActivityProduct(long activityId,
                                      long productId,
                                      BigDecimal seckillPrice,
                                      int carveStock,
                                      int perUserLimit) {
        jdbc.update(
                "INSERT INTO seckill_activity_product " +
                        "(activity_id, product_id, seckill_price, carve_stock, per_user_limit) VALUES (?, ?, ?, ?, ?)",
                activityId, productId, seckillPrice, carveStock, perUserLimit);
    }

    public int updateFrozen(long activityId, int frozen) {
        return jdbc.update("UPDATE seckill_activity SET frozen = ? WHERE id = ?", frozen, activityId);
    }

    /** 到达 start_at 但 DB 状态仍为 0 的活动（自动 0→1 同步用） */
    public List<Long> findStartDueActivityIds(int limit) {
        String sql = "SELECT id FROM seckill_activity " +
                "WHERE status = 0 AND start_at <= NOW() AND end_at > NOW() ORDER BY start_at, id LIMIT "
                + Math.max(1, limit);
        return jdbc.query(sql, (rs, i) -> rs.getLong(1));
    }

    public int updateStatus(long activityId, int status) {
        return jdbc.update("UPDATE seckill_activity SET status = ? WHERE id = ?", status, activityId);
    }

    public int addCarveStock(long activityId, long productId, int quantity) {
        return jdbc.update(
                "UPDATE seckill_activity_product SET carve_stock = carve_stock + ? " +
                        "WHERE activity_id = ? AND product_id = ?",
                quantity, activityId, productId);
    }

    public int subtractCarveStock(long activityId, long productId, int quantity) {
        return jdbc.update(
                "UPDATE seckill_activity_product SET carve_stock = carve_stock - ? " +
                        "WHERE activity_id = ? AND product_id = ? AND carve_stock >= ?",
                quantity, activityId, productId, quantity);
    }

    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }
}
