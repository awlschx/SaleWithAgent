package com.chx.saleswithagent.Repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 对账与差异证据的数据访问。
 *
 * 只负责读取对账所需的计数/台账汇总、写 seckill_reconcile_diff、查询/关闭差异；
 * 活动行锁、冻结与审计复用 SeckillAdminRepository。
 */
@Repository
public class SeckillReconcileRepository {

    private final JdbcTemplate jdbc;

    public SeckillReconcileRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record DiffRow(long id,
                          long activityId,
                          long productId,
                          String diffType,
                          String expectedJson,
                          String actualJson,
                          String status,
                          LocalDateTime createdAt,
                          Long resolvedBy,
                          LocalDateTime resolvedAt) {
    }

    /** 自动对账范围：未结束且仍在时间窗内的活动（含被冻结的活动，持续保留问题证据） */
    public List<Long> findReconcileActivityIds(int limit) {
        String sql = "SELECT id FROM seckill_activity " +
                "WHERE status <> 2 AND end_at > NOW() ORDER BY id LIMIT " + Math.max(1, limit);
        return jdbc.query(sql, (rs, i) -> rs.getLong(1));
    }

    public long countPendingOrders(long activityId, long productId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM orders o " +
                        "JOIN seckill_qualification q ON q.qualification_id = o.seckill_qualification_id " +
                        "WHERE q.activity_id = ? AND q.product_id = ? " +
                        "AND o.order_type = 1 AND o.status = '待支付'",
                Long.class, activityId, productId);
        return count == null ? 0L : count;
    }

    public long countPaidOrders(long activityId, long productId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM orders o " +
                        "JOIN seckill_qualification q ON q.qualification_id = o.seckill_qualification_id " +
                        "WHERE q.activity_id = ? AND q.product_id = ? " +
                        "AND o.order_type = 1 AND o.paid_at IS NOT NULL AND o.status <> '已取消'",
                Long.class, activityId, productId);
        return count == null ? 0L : count;
    }

    public long sumCarveDelta(long activityId, long productId) {
        Long sum = jdbc.queryForObject(
                "SELECT COALESCE(SUM(carve_delta), 0) FROM seckill_stock_ledger " +
                        "WHERE activity_id = ? AND product_id = ?",
                Long.class, activityId, productId);
        return sum == null ? 0L : sum;
    }

    public Long findOpenDiffId(long activityId, long productId, String diffType) {
        List<Long> list = jdbc.query(
                "SELECT id FROM seckill_reconcile_diff " +
                        "WHERE activity_id = ? AND product_id = ? AND diff_type = ? AND status = 'OPEN' " +
                        "ORDER BY id LIMIT 1",
                (rs, i) -> rs.getLong(1), activityId, productId, diffType);
        return list.isEmpty() ? null : list.get(0);
    }

    public long insertDiff(long activityId,
                           long productId,
                           String diffType,
                           String expectedJson,
                           String actualJson) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO seckill_reconcile_diff " +
                            "(activity_id, product_id, diff_type, expected_json, actual_json, status) " +
                            "VALUES (?, ?, ?, ?, ?, 'OPEN')",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, activityId);
            ps.setLong(2, productId);
            ps.setString(3, diffType);
            ps.setString(4, expectedJson);
            ps.setString(5, actualJson);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("seckill_reconcile_diff 主键生成失败");
        }
        return key.longValue();
    }

    public long countOpenDiffs(long activityId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM seckill_reconcile_diff WHERE activity_id = ? AND status = 'OPEN'",
                Long.class, activityId);
        return count == null ? 0L : count;
    }

    public List<DiffRow> listDiffs(String status, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        StringBuilder sql = new StringBuilder(
                "SELECT id, activity_id, product_id, diff_type, expected_json, actual_json, status, " +
                        "created_at, resolved_by, resolved_at FROM seckill_reconcile_diff ");
        List<Object> args = new java.util.ArrayList<>();
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status.trim())) {
            sql.append("WHERE status = ? ");
            args.add(status.trim().toUpperCase());
        }
        sql.append("ORDER BY id DESC LIMIT ").append(safeLimit);
        return jdbc.query(sql.toString(), (rs, i) -> new DiffRow(
                rs.getLong("id"),
                rs.getLong("activity_id"),
                rs.getLong("product_id"),
                rs.getString("diff_type"),
                rs.getString("expected_json"),
                rs.getString("actual_json"),
                rs.getString("status"),
                toLocalDateTime(rs.getTimestamp("created_at")),
                (Long) rs.getObject("resolved_by", Long.class),
                toLocalDateTime(rs.getTimestamp("resolved_at"))), args.toArray());
    }

    public DiffRow findDiffForUpdate(long diffId) {
        List<DiffRow> list = jdbc.query(
                "SELECT id, activity_id, product_id, diff_type, expected_json, actual_json, status, " +
                        "created_at, resolved_by, resolved_at FROM seckill_reconcile_diff WHERE id = ? FOR UPDATE",
                (rs, i) -> new DiffRow(
                        rs.getLong("id"),
                        rs.getLong("activity_id"),
                        rs.getLong("product_id"),
                        rs.getString("diff_type"),
                        rs.getString("expected_json"),
                        rs.getString("actual_json"),
                        rs.getString("status"),
                        toLocalDateTime(rs.getTimestamp("created_at")),
                        (Long) rs.getObject("resolved_by", Long.class),
                        toLocalDateTime(rs.getTimestamp("resolved_at"))), diffId);
        return list.isEmpty() ? null : list.get(0);
    }

    public int markDiffFixed(long diffId, long operatorId) {
        return jdbc.update(
                "UPDATE seckill_reconcile_diff SET status = 'FIXED', resolved_by = ?, resolved_at = NOW() " +
                        "WHERE id = ? AND status = 'OPEN'",
                operatorId, diffId);
    }

    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }
}
