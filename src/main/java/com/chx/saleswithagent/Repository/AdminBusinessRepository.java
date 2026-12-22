package com.chx.saleswithagent.Repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 业务经营看板聚合查询（只读）。订单/成交口径按订单创建时间，退款按退款完成时间。 */
@Repository
public class AdminBusinessRepository {

    public static final long LOW_STOCK_THRESHOLD = 10L;

    private final JdbcTemplate jdbc;

    public AdminBusinessRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record OrderSummary(long totalOrders, long paidOrders, BigDecimal gmv,
                               long paidSeckillOrders, long paidNormalOrders,
                               BigDecimal seckillGmv, BigDecimal normalGmv,
                               long canceledOrders, long pendingPaymentOrders) {
    }

    public record DailyPaid(long paidOrders, BigDecimal gmv) {
    }

    public record TypeSummary(int orderType, long totalOrders, long paidOrders, BigDecimal gmv) {
    }

    public record TopProduct(long productId, String productName, long quantity, BigDecimal gmv) {
    }

    public record AfterSaleCount(String status, long count) {
    }

    public record Snapshot(long userCount, long productCount, long lowStockProducts,
                           long activeCoupons, long enabledBanners,
                           long activeActivities, long frozenActivities,
                           long openReconcileDiffs, long pendingAfterSales) {
    }

    public OrderSummary summary(LocalDateTime start, LocalDateTime end) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) AS total_orders, " +
                        "COALESCE(SUM(CASE WHEN paid_at IS NOT NULL THEN 1 ELSE 0 END), 0) AS paid_orders, " +
                        "COALESCE(SUM(CASE WHEN paid_at IS NOT NULL THEN pay_amount ELSE 0 END), 0) AS gmv, " +
                        "COALESCE(SUM(CASE WHEN paid_at IS NOT NULL AND order_type = 1 THEN 1 ELSE 0 END), 0) AS paid_seckill_orders, " +
                        "COALESCE(SUM(CASE WHEN paid_at IS NOT NULL AND order_type = 0 THEN 1 ELSE 0 END), 0) AS paid_normal_orders, " +
                        "COALESCE(SUM(CASE WHEN paid_at IS NOT NULL AND order_type = 1 THEN pay_amount ELSE 0 END), 0) AS seckill_gmv, " +
                        "COALESCE(SUM(CASE WHEN paid_at IS NOT NULL AND order_type = 0 THEN pay_amount ELSE 0 END), 0) AS normal_gmv, " +
                        "COALESCE(SUM(CASE WHEN status = '已取消' THEN 1 ELSE 0 END), 0) AS canceled_orders, " +
                        "COALESCE(SUM(CASE WHEN status = '待支付' THEN 1 ELSE 0 END), 0) AS pending_payment_orders " +
                        "FROM orders WHERE created_at >= ? AND created_at < ?",
                (rs, i) -> new OrderSummary(
                        rs.getLong("total_orders"),
                        rs.getLong("paid_orders"),
                        money(rs.getBigDecimal("gmv")),
                        rs.getLong("paid_seckill_orders"),
                        rs.getLong("paid_normal_orders"),
                        money(rs.getBigDecimal("seckill_gmv")),
                        money(rs.getBigDecimal("normal_gmv")),
                        rs.getLong("canceled_orders"),
                        rs.getLong("pending_payment_orders")),
                Timestamp.valueOf(start), Timestamp.valueOf(end));
    }

    public BigDecimal refundAmount(LocalDateTime start, LocalDateTime end) {
        BigDecimal value = jdbc.queryForObject(
                "SELECT COALESCE(SUM(refund_amount), 0) FROM after_sale_tickets " +
                        "WHERE status = 'COMPLETED' AND refunded_at >= ? AND refunded_at < ?",
                BigDecimal.class, Timestamp.valueOf(start), Timestamp.valueOf(end));
        return money(value);
    }

    public Map<LocalDate, Long> totalOrdersByDay(LocalDateTime start, LocalDateTime end) {
        Map<LocalDate, Long> result = new LinkedHashMap<>();
        jdbc.query(
                "SELECT DATE(created_at) AS d, COUNT(*) AS c FROM orders " +
                        "WHERE created_at >= ? AND created_at < ? GROUP BY DATE(created_at)",
                rs -> {
                    result.put(rs.getDate("d").toLocalDate(), rs.getLong("c"));
                }, Timestamp.valueOf(start), Timestamp.valueOf(end));
        return result;
    }

    public Map<LocalDate, DailyPaid> paidOrdersByDay(LocalDateTime start, LocalDateTime end) {
        Map<LocalDate, DailyPaid> result = new LinkedHashMap<>();
        jdbc.query(
                "SELECT DATE(created_at) AS d, " +
                        "COALESCE(SUM(CASE WHEN paid_at IS NOT NULL THEN 1 ELSE 0 END), 0) AS paid_orders, " +
                        "COALESCE(SUM(CASE WHEN paid_at IS NOT NULL THEN pay_amount ELSE 0 END), 0) AS gmv " +
                        "FROM orders WHERE created_at >= ? AND created_at < ? GROUP BY DATE(created_at)",
                rs -> {
                    result.put(rs.getDate("d").toLocalDate(),
                            new DailyPaid(rs.getLong("paid_orders"), money(rs.getBigDecimal("gmv"))));
                }, Timestamp.valueOf(start), Timestamp.valueOf(end));
        return result;
    }

    public Map<LocalDate, BigDecimal> refundsByDay(LocalDateTime start, LocalDateTime end) {
        Map<LocalDate, BigDecimal> result = new LinkedHashMap<>();
        jdbc.query(
                "SELECT DATE(refunded_at) AS d, COALESCE(SUM(refund_amount), 0) AS refund_amount " +
                        "FROM after_sale_tickets WHERE status = 'COMPLETED' " +
                        "AND refunded_at >= ? AND refunded_at < ? GROUP BY DATE(refunded_at)",
                rs -> {
                    Date d = rs.getDate("d");
                    if (d != null) {
                        result.put(d.toLocalDate(), money(rs.getBigDecimal("refund_amount")));
                    }
                }, Timestamp.valueOf(start), Timestamp.valueOf(end));
        return result;
    }

    public List<TypeSummary> orderTypeSummary(LocalDateTime start, LocalDateTime end) {
        return jdbc.query(
                "SELECT order_type, COUNT(*) AS total_orders, " +
                        "COALESCE(SUM(CASE WHEN paid_at IS NOT NULL THEN 1 ELSE 0 END), 0) AS paid_orders, " +
                        "COALESCE(SUM(CASE WHEN paid_at IS NOT NULL THEN pay_amount ELSE 0 END), 0) AS gmv " +
                        "FROM orders WHERE created_at >= ? AND created_at < ? GROUP BY order_type ORDER BY order_type",
                (rs, i) -> new TypeSummary(rs.getInt("order_type"), rs.getLong("total_orders"),
                        rs.getLong("paid_orders"), money(rs.getBigDecimal("gmv"))),
                Timestamp.valueOf(start), Timestamp.valueOf(end));
    }

    public List<TopProduct> topProducts(LocalDateTime start, LocalDateTime end, int limit) {
        int safeLimit = Math.max(1, Math.min(20, limit));
        return jdbc.query(
                "SELECT oi.product_id, MAX(oi.product_name) AS product_name, " +
                        "COALESCE(SUM(oi.quantity), 0) AS quantity, " +
                        "COALESCE(SUM(oi.price * oi.quantity), 0) AS gmv " +
                        "FROM orders o JOIN order_items oi ON oi.order_id = o.id " +
                        "WHERE o.created_at >= ? AND o.created_at < ? AND o.paid_at IS NOT NULL " +
                        "GROUP BY oi.product_id ORDER BY quantity DESC, gmv DESC LIMIT " + safeLimit,
                (rs, i) -> new TopProduct(rs.getLong("product_id"), rs.getString("product_name"),
                        rs.getLong("quantity"), money(rs.getBigDecimal("gmv"))),
                Timestamp.valueOf(start), Timestamp.valueOf(end));
    }

    public List<AfterSaleCount> afterSaleCounts(LocalDateTime start, LocalDateTime end) {
        return jdbc.query(
                "SELECT status, COUNT(*) AS c FROM after_sale_tickets " +
                        "WHERE created_at >= ? AND created_at < ? GROUP BY status",
                (rs, i) -> new AfterSaleCount(rs.getString("status"), rs.getLong("c")),
                Timestamp.valueOf(start), Timestamp.valueOf(end));
    }

    public Snapshot snapshot() {
        return new Snapshot(
                queryLong("SELECT COUNT(*) FROM users"),
                queryLong("SELECT COUNT(*) FROM products"),
                queryLong("SELECT COUNT(*) FROM products WHERE stock <= " + LOW_STOCK_THRESHOLD),
                queryLong("SELECT COUNT(*) FROM coupon_templates WHERE status = 1"),
                queryLong("SELECT COUNT(*) FROM banners WHERE enabled = 1"),
                queryLong("SELECT COUNT(*) FROM seckill_activity WHERE status <> 2 AND end_at > NOW()"),
                queryLong("SELECT COUNT(*) FROM seckill_activity WHERE status <> 2 AND end_at > NOW() AND frozen = 1"),
                queryLong("SELECT COUNT(*) FROM seckill_reconcile_diff WHERE status = 'OPEN'"),
                queryLong("SELECT COUNT(*) FROM after_sale_tickets WHERE status = 'PENDING_REVIEW'"));
    }

    private long queryLong(String sql) {
        Long value = jdbc.queryForObject(sql, Long.class);
        return value == null ? 0L : value;
    }

    private BigDecimal money(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
