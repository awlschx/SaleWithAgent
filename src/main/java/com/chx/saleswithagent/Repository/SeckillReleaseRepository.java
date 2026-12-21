package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 秒杀统一释放路径的数据访问。
 *
 * 覆盖：活动进行中系统失败回活动池、15 分钟支付超时、用户取消、活动结束回收与关单。
 * 与 SeckillOrderRepository（落单消费者）共用同一套秒杀表；释放动作的幂等最终由
 * seckill_stock_ledger.idem_key 唯一键 + 订单/资格状态 CAS 保证。
 */
@Repository
public class SeckillReleaseRepository {

    private final JdbcTemplate jdbc;

    public SeckillReleaseRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record ActivityRow(long id, int status, int frozen, LocalDateTime startAt, LocalDateTime endAt) {
    }

    public record ActivityProductRow(long productId, int carveStock) {
    }

    public record QualificationRow(String qualificationId,
                                   long activityId,
                                   long productId,
                                   long userId,
                                   int status,
                                   String reasonCode,
                                   String orderNo) {
    }

    public record OrderReleaseRow(long id,
                                  String orderNo,
                                  long userId,
                                  String status,
                                  Integer orderType,
                                  String qualificationId) {
    }

    /** 到期未支付的秒杀单（待支付 + pay_expire_at <= now） */
    public List<String> findTimeoutOrderNos(int limit) {
        String sql = "SELECT order_no FROM orders " +
                "WHERE order_type = 1 AND status = '待支付' " +
                "AND pay_expire_at IS NOT NULL AND pay_expire_at <= NOW() " +
                "ORDER BY pay_expire_at, id LIMIT " + Math.max(1, limit);
        return jdbc.query(sql, (rs, i) -> rs.getString(1));
    }

    /** 到达结束时间的活动（包括处理失败后状态仍为未结束、需要重试的活动） */
    public List<Long> findDueActivityIds(int limit) {
        String sql = "SELECT id FROM seckill_activity " +
                "WHERE status <> 2 AND end_at <= NOW() ORDER BY end_at, id LIMIT " + Math.max(1, limit);
        return jdbc.query(sql, (rs, i) -> rs.getLong(1));
    }

    public List<ActivityProductRow> findActivityProducts(long activityId) {
        return jdbc.query(
                "SELECT product_id, carve_stock FROM seckill_activity_product " +
                        "WHERE activity_id = ? ORDER BY product_id",
                (rs, i) -> new ActivityProductRow(rs.getLong("product_id"), rs.getInt("carve_stock")),
                activityId);
    }

    public ActivityRow lockActivity(long activityId) {
        List<ActivityRow> list = jdbc.query(
                "SELECT id, status, frozen, start_at, end_at FROM seckill_activity WHERE id = ? FOR UPDATE",
                (rs, i) -> new ActivityRow(
                        rs.getLong("id"),
                        rs.getInt("status"),
                        rs.getInt("frozen"),
                        toLocalDateTime(rs.getTimestamp("start_at")),
                        toLocalDateTime(rs.getTimestamp("end_at"))),
                activityId);
        return list.isEmpty() ? null : list.get(0);
    }

    public int markActivityEnded(long activityId) {
        return jdbc.update("UPDATE seckill_activity SET status = 2 WHERE id = ? AND status <> 2", activityId);
    }

    public OrderReleaseRow findOrderForRelease(String orderNo) {
        return findOrder(orderNo, false);
    }

    public OrderReleaseRow lockOrderForRelease(String orderNo) {
        return findOrder(orderNo, true);
    }

    private OrderReleaseRow findOrder(String orderNo, boolean forUpdate) {
        String sql = "SELECT id, order_no, user_id, status, order_type, seckill_qualification_id " +
                "FROM orders WHERE order_no = ?" + (forUpdate ? " FOR UPDATE" : "");
        List<OrderReleaseRow> list = jdbc.query(sql, (rs, i) -> new OrderReleaseRow(
                rs.getLong("id"),
                rs.getString("order_no"),
                rs.getLong("user_id"),
                rs.getString("status"),
                rs.getInt("order_type"),
                rs.getString("seckill_qualification_id")), orderNo);
        return list.isEmpty() ? null : list.get(0);
    }

    public int markOrderCanceled(long orderId) {
        return jdbc.update("UPDATE orders SET status = '已取消' WHERE id = ? AND status = '待支付'", orderId);
    }

    public List<String> findPendingOrderNosByActivity(long activityId) {
        return jdbc.query(
                "SELECT o.order_no FROM orders o " +
                        "JOIN seckill_qualification q ON q.qualification_id = o.seckill_qualification_id " +
                        "WHERE q.activity_id = ? AND o.order_type = 1 AND o.status = '待支付' " +
                        "ORDER BY o.id",
                (rs, i) -> rs.getString(1),
                activityId);
    }

    public QualificationRow findQualification(String qualificationId) {
        return findQualification(qualificationId, false);
    }

    public QualificationRow lockQualification(String qualificationId) {
        return findQualification(qualificationId, true);
    }

    private QualificationRow findQualification(String qualificationId, boolean forUpdate) {
        String sql = "SELECT qualification_id, activity_id, product_id, user_id, status, reason_code, order_no " +
                "FROM seckill_qualification WHERE qualification_id = ?" + (forUpdate ? " FOR UPDATE" : "");
        List<QualificationRow> list = jdbc.query(sql, (rs, i) -> new QualificationRow(
                rs.getString("qualification_id"),
                rs.getLong("activity_id"),
                rs.getLong("product_id"),
                rs.getLong("user_id"),
                rs.getInt("status"),
                rs.getString("reason_code"),
                rs.getString("order_no")), qualificationId);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 无订单终态失败（系统繁忙 / 活动结束在途失败）：落一条失败资格 */
    public void insertFailedQualification(String qualificationId,
                                          long activityId,
                                          long productId,
                                          long userId,
                                          String reasonCode) {
        jdbc.update(
                "INSERT INTO seckill_qualification " +
                        "(qualification_id, activity_id, product_id, user_id, status, reason_code) " +
                        "VALUES (?, ?, ?, ?, 2, ?)",
                qualificationId, activityId, productId, userId, reasonCode);
    }

    /** 待支付订单关闭：资格从已成单变为已释放，active_flag 随状态变为 NULL，允许用户重新抢 */
    public int markQualificationReleased(String qualificationId, String reasonCode) {
        return jdbc.update(
                "UPDATE seckill_qualification SET status = 3, reason_code = ?, version = version + 1 " +
                        "WHERE qualification_id = ? AND status = 1",
                reasonCode, qualificationId);
    }

    /** 已支付订单售后退款：资格变为已退款（status=4，不恢复购买资格） */
    public int markQualificationRefunded(String qualificationId, String orderNo) {
        return jdbc.update(
                "UPDATE seckill_qualification SET status = 4, reason_code = 'REFUNDED', version = version + 1 " +
                        "WHERE qualification_id = ? AND status = 1 AND order_no = ?",
                qualificationId, orderNo);
    }

    /** 已支付订单售后退款：订单从当前已支付状态转为已取消，sales_counted 清零（保留 paid_at/payment_no 审计） */
    public int markPaidOrderRefunded(long orderId, String expectedStatus) {
        return jdbc.update(
                "UPDATE orders SET status = '已取消', sales_counted = 0 " +
                        "WHERE id = ? AND status = ?",
                orderId, expectedStatus);
    }

    /** 退款回退销量，防止减成负数；返回 0 只告警不阻断 */
    public int decreaseProductSales(long productId, int quantity) {
        return jdbc.update(
                "UPDATE products SET sales = sales - ? WHERE id = ? AND sales >= ?",
                quantity, productId, quantity);
    }

    public boolean ledgerExists(String idemKey) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM seckill_stock_ledger WHERE idem_key = ?", Integer.class, idemKey);
        return count != null && count > 0;
    }

    public int insertLedger(long activityId,
                            long productId,
                            String qualificationId,
                            String bizType,
                            int productDelta,
                            int carveDelta,
                            String idemKey,
                            String remark) {
        return jdbc.update(
                "INSERT INTO seckill_stock_ledger " +
                        "(activity_id, product_id, qualification_id, biz_type, product_delta, carve_delta, " +
                        "idem_key, remark) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                activityId, productId, qualificationId, bizType, productDelta, carveDelta, idemKey, remark);
    }

    public int addProductStock(long productId, int delta) {
        return jdbc.update("UPDATE products SET stock = stock + ? WHERE id = ?", delta, productId);
    }

    public int subtractCarveStock(long activityId, long productId, int delta) {
        return jdbc.update(
                "UPDATE seckill_activity_product SET carve_stock = carve_stock - ? " +
                        "WHERE activity_id = ? AND product_id = ? AND carve_stock >= ?",
                delta, activityId, productId, delta);
    }

    /**
     * 纠正：活动结束与“释放回活动池”的 Redis 投影竞争时，池子已被回收，本次释放需要改为退回商品库存。
     * 由 afterCommit 回调触发，用 REQUIRES_NEW 开启新事务；幂等键保证只纠正一次。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void applyReleaseCorrectionToProductStock(long activityId, long productId, String qualificationId) {
        String idemKey = "QUAL:" + qualificationId + ":RELEASE_PRODUCT_CORRECTION";
        if (ledgerExists(idemKey)) {
            return;
        }
        try {
            insertLedger(activityId, productId, qualificationId, "RELEASE_PRODUCT", 1, -1,
                    idemKey, "活动已结束后释放回退商品库存纠正");
        } catch (DuplicateKeyException e) {
            return;
        }
        if (addProductStock(productId, 1) != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品不存在，无法纠正秒杀库存");
        }
        if (subtractCarveStock(activityId, productId, 1) != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, "活动库存台账不一致，无法纠正秒杀库存");
        }
    }

    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }
}
