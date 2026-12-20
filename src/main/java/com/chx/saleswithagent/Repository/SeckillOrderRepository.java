package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 秒杀落单消费者使用的数据访问。
 *
 * 只负责秒杀侧的活动/资格/台账查询写入；订单与明细的插入仍走
 * OrdersRepository.createSeckillPendingOrder，保证订单号生成、幂等/唯一索引等
 * 延续原订单仓储的约定，不另起一套订单表。
 */
@Repository
public class SeckillOrderRepository {

    private final JdbcTemplate jdbc;

    public SeckillOrderRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 资格行快照；status: 0处理中 1已成单 2失败 3已释放 4已退款 */
    public record QualificationSnapshot(String qualificationId,
                                        long activityId,
                                        long productId,
                                        long userId,
                                        int status,
                                        String reasonCode,
                                        String orderNo) {
    }

    /** 活动 + 活动商品 + 时间窗/价格/划出库存快照 */
    public record ActivityProductSnapshot(long activityId,
                                          long productId,
                                          int activityStatus,
                                          int frozen,
                                          LocalDateTime startAt,
                                          LocalDateTime endAt,
                                          BigDecimal seckillPrice,
                                          int carveStock) {
    }

    public record ProductSnapshot(long id, String name, String spec) {
    }

    /** 活动商品引用：中继据此发现需要读取的 Redis Stream 键 */
    public record ActivityProductRef(long activityId, long productId) {
    }

    /** Redis Stream 中继发现流用：活动商品表是流的来源目录 */
    public List<ActivityProductRef> listActivityProductRefs() {
        return jdbc.query(
                "SELECT activity_id, product_id FROM seckill_activity_product ORDER BY activity_id, product_id",
                (rs, i) -> new ActivityProductRef(rs.getLong("activity_id"), rs.getLong("product_id")));
    }

    public QualificationSnapshot findQualification(String qualificationId) {
        String sql = "SELECT qualification_id, activity_id, product_id, user_id, status, reason_code, order_no " +
                "FROM seckill_qualification WHERE qualification_id = ?";
        List<QualificationSnapshot> list = jdbc.query(sql, (rs, i) -> new QualificationSnapshot(
                rs.getString("qualification_id"),
                rs.getLong("activity_id"),
                rs.getLong("product_id"),
                rs.getLong("user_id"),
                rs.getInt("status"),
                rs.getString("reason_code"),
                rs.getString("order_no")), qualificationId);
        return list.isEmpty() ? null : list.get(0);
    }

    public ActivityProductSnapshot findActivityProduct(long activityId, long productId) {
        String sql = "SELECT a.id AS activity_id, ap.product_id, a.status AS activity_status, a.frozen, " +
                "a.start_at, a.end_at, ap.seckill_price, ap.carve_stock " +
                "FROM seckill_activity a " +
                "JOIN seckill_activity_product ap ON ap.activity_id = a.id " +
                "WHERE a.id = ? AND ap.product_id = ?";
        List<ActivityProductSnapshot> list = jdbc.query(sql, (rs, i) -> new ActivityProductSnapshot(
                rs.getLong("activity_id"),
                rs.getLong("product_id"),
                rs.getInt("activity_status"),
                rs.getInt("frozen"),
                toLocalDateTime(rs.getTimestamp("start_at")),
                toLocalDateTime(rs.getTimestamp("end_at")),
                rs.getBigDecimal("seckill_price"),
                rs.getInt("carve_stock")), activityId, productId);
        return list.isEmpty() ? null : list.get(0);
    }

    public ProductSnapshot findProduct(long productId) {
        List<ProductSnapshot> list = jdbc.query(
                "SELECT id, name, spec FROM products WHERE id = ?",
                (rs, i) -> new ProductSnapshot(rs.getLong("id"), rs.getString("name"), rs.getString("spec")),
                productId);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 落单成功：写入已成单资格，order_no 与订单关联 */
    public void insertOrderedQualification(String qualificationId,
                                           long activityId,
                                           long productId,
                                           long userId,
                                           String orderNo) {
        jdbc.update(
                "INSERT INTO seckill_qualification " +
                        "(qualification_id, activity_id, product_id, user_id, status, order_no) " +
                        "VALUES (?, ?, ?, ?, 1, ?)",
                qualificationId, activityId, productId, userId, orderNo);
    }

    /** 活动结束瞬间仍在途：落一条失败资格，原因 ACTIVITY_ENDED */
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

    /**
     * 活动结束后的在途资格释放：把该资格占用的 1 件库存退回商品库存。
     *
     * 幂等由台账 uk_seckill_ledger_idem (idem_key = QUAL:<id>:RELEASE) 保证；
     * 商品库存与活动划出净额（carve_stock）同事务变更，避免只退一边。
     * 活动进行中因系统失败/超时/取消回活动池的释放由后续释放路径实现（需同步 Redis 池）。
     */
    public void releaseOneToProductStock(String qualificationId, long activityId, long productId) {
        int ledgerRows = jdbc.update(
                "INSERT INTO seckill_stock_ledger " +
                        "(activity_id, product_id, qualification_id, biz_type, product_delta, carve_delta, " +
                        "idem_key, remark) " +
                        "VALUES (?, ?, ?, 'RELEASE_PRODUCT', 1, -1, ?, ?)",
                activityId, productId, qualificationId,
                "QUAL:" + qualificationId + ":RELEASE",
                "活动结束后在途资格判失败，释放回商品库存");
        if (ledgerRows != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀库存释放台账写入失败");
        }

        int productRows = jdbc.update(
                "UPDATE products SET stock = stock + 1 WHERE id = ?", productId);
        if (productRows != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品不存在，无法释放秒杀库存");
        }

        int carveRows = jdbc.update(
                "UPDATE seckill_activity_product SET carve_stock = carve_stock - 1 " +
                        "WHERE activity_id = ? AND product_id = ? AND carve_stock >= 1",
                activityId, productId);
        if (carveRows != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, "活动库存台账不一致，无法释放秒杀库存");
        }
    }

    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }
}
