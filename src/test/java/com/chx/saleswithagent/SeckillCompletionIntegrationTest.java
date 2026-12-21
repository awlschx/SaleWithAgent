package com.chx.saleswithagent;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.AfterSaleStatus;
import com.chx.saleswithagent.Constant.AfterSaleType;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.AfterSaleApplyDTO;
import com.chx.saleswithagent.DTO.AfterSaleItemDTO;
import com.chx.saleswithagent.Repository.SeckillReconcileRepository;
import com.chx.saleswithagent.Service.AfterSaleService;
import com.chx.saleswithagent.Service.OrdersService;
import com.chx.saleswithagent.Service.SeckillAdminService;
import com.chx.saleswithagent.Service.SeckillMonitorService;
import com.chx.saleswithagent.Service.SeckillPaymentService;
import com.chx.saleswithagent.Service.SeckillRefundService;
import com.chx.saleswithagent.Service.SeckillResultService;
import com.chx.saleswithagent.VO.AfterSaleTicketVO;
import com.chx.saleswithagent.VO.OrdersVO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.VO.SeckillActivityAdminVO;
import com.chx.saleswithagent.VO.SeckillActivityProductAdminVO;
import com.chx.saleswithagent.VO.SeckillMonitorOverviewVO;
import com.chx.saleswithagent.VO.SeckillPaymentCallbackVO;
import com.chx.saleswithagent.VO.SeckillSubmitVO;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 秒杀补齐能力集成测试：模拟支付、结果查询、已支付售后退款（DB 副作用/台账/资格4/幂等）。
 * 测试方法 @Transactional 回滚；退款 afterCommit 的 Redis 投影在回滚事务中不会触发，因此不依赖 Redis。
 */
@SpringBootTest
@Transactional
class SeckillCompletionIntegrationTest {

    private static final long USER_ID = 900002L;

    @Resource
    private JdbcTemplate jdbc;
    @Resource
    private SeckillPaymentService seckillPaymentService;
    @Resource
    private SeckillResultService seckillResultService;
    @Resource
    private AfterSaleService afterSaleService;
    @Resource
    private OrdersService ordersService;
    @Resource
    private SeckillRefundService seckillRefundService;
    @Resource
    private SeckillReconcileRepository seckillReconcileRepository;
    @Resource
    private SeckillMonitorService seckillMonitorService;
    @Resource
    private SeckillAdminService seckillAdminService;

    private record Fixture(long activityId, long productId, long orderId, long orderItemId,
                           String orderNo, String qualificationId) {
    }

    private Fixture createFixture(String orderStatus, boolean paid, boolean salesCounted,
                                  LocalDateTime receiveTime) {
        String productName = "秒杀售后测试商品" + System.nanoTime();
        KeyHolder productKey = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO products (name, spec, category, price, sales, stock) VALUES (?, ?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, productName);
            ps.setString(2, "默认");
            ps.setString(3, "耳机");
            ps.setBigDecimal(4, new BigDecimal("99.00"));
            ps.setInt(5, 20);
            ps.setInt(6, 10);
            return ps;
        }, productKey);
        long productId = productKey.getKey().longValue();

        KeyHolder activityKey = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO seckill_activity (name, start_at, end_at, status, frozen) " +
                            "VALUES (?, DATE_SUB(NOW(), INTERVAL 1 HOUR), DATE_ADD(NOW(), INTERVAL 1 HOUR), 1, 0)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, "秒杀售后测试活动" + System.nanoTime());
            return ps;
        }, activityKey);
        long activityId = activityKey.getKey().longValue();

        jdbc.update("INSERT INTO seckill_activity_product " +
                        "(activity_id, product_id, seckill_price, carve_stock, per_user_limit) " +
                        "VALUES (?, ?, ?, 1, 1)",
                activityId, productId, new BigDecimal("49.00"));
        // 与生产同口径的划出流水：商品库存 -1、活动 carve +1
        jdbc.update("INSERT INTO seckill_stock_ledger " +
                        "(activity_id, product_id, biz_type, product_delta, carve_delta, idem_key, remark) " +
                        "VALUES (?, ?, 'CARVE_IN', -1, 1, ?, '测试初始化')",
                activityId, productId, "CARVE:test-" + System.nanoTime());

        String orderNo = "SKTEST" + System.nanoTime() + ThreadLocalRandom.current().nextInt(10, 99);
        String qualificationId = UUID.randomUUID().toString();
        KeyHolder orderKey = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO orders (order_no, user_id, status, order_type, seckill_qualification_id, " +
                            "pay_expire_at, paid_at, payment_no, item_amount, ship_fee, discount, pay_amount, " +
                            "address_snapshot, stock_deducted, sales_counted, created_at, receive_time) " +
                            "VALUES (?, ?, ?, 1, ?, DATE_ADD(NOW(), INTERVAL 15 MINUTE), ?, ?, ?, 0, 0, ?, '{}', 0, ?, NOW(), ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, orderNo);
            ps.setLong(2, USER_ID);
            ps.setString(3, orderStatus);
            ps.setString(4, qualificationId);
            ps.setTimestamp(5, paid ? Timestamp.valueOf(LocalDateTime.now()) : null);
            ps.setString(6, paid ? "MOCKPAY-" + orderNo : null);
            ps.setBigDecimal(7, new BigDecimal("49.00"));
            ps.setBigDecimal(8, new BigDecimal("49.00"));
            ps.setInt(9, salesCounted ? 1 : 0);
            ps.setTimestamp(10, receiveTime == null ? null : Timestamp.valueOf(receiveTime));
            return ps;
        }, orderKey);
        long orderId = orderKey.getKey().longValue();

        KeyHolder itemKey = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO order_items (order_id, product_id, product_name, spec, price, quantity) " +
                            "VALUES (?, ?, ?, '默认', ?, 1)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, orderId);
            ps.setLong(2, productId);
            ps.setString(3, productName);
            ps.setBigDecimal(4, new BigDecimal("49.00"));
            return ps;
        }, itemKey);
        long orderItemId = itemKey.getKey().longValue();

        jdbc.update("INSERT INTO seckill_qualification " +
                        "(qualification_id, activity_id, product_id, user_id, status, order_no) " +
                        "VALUES (?, ?, ?, ?, 1, ?)",
                qualificationId, activityId, productId, USER_ID, orderNo);
        return new Fixture(activityId, productId, orderId, orderItemId, orderNo, qualificationId);
    }

    private Fixture createPendingFixture() {
        return createFixture("待支付", false, false, null);
    }

    private Fixture createPaidFixture() {
        return createFixture("待发货", true, true, null);
    }

    private AfterSaleApplyDTO applyDto(Fixture fixture, String type) {
        AfterSaleItemDTO item = new AfterSaleItemDTO();
        item.setOrderItemId(fixture.orderItemId());
        item.setQuantity(1);
        AfterSaleApplyDTO dto = new AfterSaleApplyDTO();
        dto.setOrderNo(fixture.orderNo());
        dto.setAfterSaleType(type);
        dto.setItems(List.of(item));
        dto.setReasonCode("NOT_WANTED");
        dto.setReasonText("秒杀测试售后");
        dto.setSelfReportedFacts(Map.of("itemOpened", false, "qualityIssue", false, "description", "测试"));
        return dto;
    }

    private Map<String, Object> product(Fixture fixture) {
        return jdbc.queryForMap("SELECT stock, sales FROM products WHERE id = ?", fixture.productId());
    }

    private long outboxCount(String aggregateId, String eventType) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_event WHERE aggregate_id = ? AND event_type = ?",
                Long.class, aggregateId, eventType);
        return count == null ? 0 : count;
    }

    @Test
    void mockPayMarksPaidAndWritesOutboxAndIsIdempotent() {
        Fixture fixture = createPendingFixture();
        assertEquals("待支付", jdbc.queryForObject(
                "SELECT status FROM orders WHERE id = ?", String.class, fixture.orderId()));

        SeckillPaymentCallbackVO paid = seckillPaymentService.mockPay(fixture.orderNo(), USER_ID);
        assertTrue(paid.isAccepted());
        assertEquals(SeckillPaymentCallbackVO.OUTCOME_PAID, paid.getOutcome());
        assertEquals("待发货", paid.getOrderStatus());
        assertEquals("MOCKPAY-" + fixture.orderNo(), paid.getPaymentNo());

        Map<String, Object> order = jdbc.queryForMap(
                "SELECT status, paid_at, payment_no, sales_counted FROM orders WHERE id = ?", fixture.orderId());
        assertEquals("待发货", order.get("status"));
        assertNotNull(order.get("paid_at"));
        assertEquals("MOCKPAY-" + fixture.orderNo(), order.get("payment_no"));
        assertEquals(1, ((Number) order.get("sales_counted")).intValue());
        assertEquals(21, ((Number) product(fixture).get("sales")).intValue());
        assertEquals(1, outboxCount(fixture.orderNo(), "order.paid"));

        // 重复点击支付：幂等返回 ALREADY_PAID，不再加销量、不再写事件
        SeckillPaymentCallbackVO replay = seckillPaymentService.mockPay(fixture.orderNo(), USER_ID);
        assertTrue(replay.isAccepted());
        assertEquals(SeckillPaymentCallbackVO.OUTCOME_ALREADY_PAID, replay.getOutcome());
        assertEquals("MOCKPAY-" + fixture.orderNo(), replay.getPaymentNo());
        assertEquals(21, ((Number) product(fixture).get("sales")).intValue());
        assertEquals(1, outboxCount(fixture.orderNo(), "order.paid"));

        // 结果查询：DB 资格为权威，返回 SUCCESS + 订单号
        SeckillSubmitVO result = seckillResultService.queryResult(
                fixture.activityId(), fixture.productId(), fixture.qualificationId(), USER_ID);
        assertEquals(SeckillSubmitVO.STATE_SUCCESS, result.getState());
        assertEquals(fixture.orderNo(), result.getOrderNo());
        assertNotNull(result.getPayExpireAt());

        // 他人查看同一资格：不泄露订单信息
        BizException forbidden = assertThrows(BizException.class, () -> seckillResultService.queryResult(
                fixture.activityId(), fixture.productId(), fixture.qualificationId(), 900099L));
        assertEquals(ErrorCode.ORDER_NOT_FOUND, forbidden.getErrorCode());
    }

    @Test
    void seckillAfterSaleRefundRestoresProductStockAndBlocksRebuy() {
        Fixture fixture = createPaidFixture();

        // 秒杀已支付单只支持仅退款，退货退款在申请入口即被拒绝
        BizException returnRefund = assertThrows(BizException.class,
                () -> afterSaleService.apply(applyDto(fixture, AfterSaleType.RETURN_REFUND.name()), USER_ID, "sk-" + System.nanoTime()));
        assertEquals(ErrorCode.AFTER_SALE_NOT_ALLOWED, returnRefund.getErrorCode());

        AfterSaleTicketVO ticket = afterSaleService.apply(
                applyDto(fixture, AfterSaleType.REFUND_ONLY.name()), USER_ID, "sk-" + System.nanoTime());
        assertEquals(AfterSaleStatus.PENDING_REVIEW.name(), ticket.getStatus());
        assertEquals(0, new BigDecimal("49.00").compareTo(ticket.getApplyAmount()));

        AfterSaleTicketVO approved = afterSaleService.approve(ticket.getTicketNo(), null, 1L);
        assertEquals(AfterSaleStatus.COMPLETED.name(), approved.getStatus());
        assertNotNull(approved.getRefundedAt());

        // 商品库存 +1、销量 -1、活动 carve -1；订单取消但保留支付审计字段；sales_counted 清零
        Map<String, Object> product = product(fixture);
        assertEquals(11, ((Number) product.get("stock")).intValue());
        assertEquals(19, ((Number) product.get("sales")).intValue());
        Integer carve = jdbc.queryForObject(
                "SELECT carve_stock FROM seckill_activity_product WHERE activity_id = ? AND product_id = ?",
                Integer.class, fixture.activityId(), fixture.productId());
        assertEquals(0, carve);
        Map<String, Object> order = jdbc.queryForMap(
                "SELECT status, paid_at, sales_counted FROM orders WHERE id = ?", fixture.orderId());
        assertEquals("已取消", order.get("status"));
        assertNotNull(order.get("paid_at"));
        assertEquals(0, ((Number) order.get("sales_counted")).intValue());

        // 资格不恢复：status=4，reason_code=REFUNDED；台账唯一键 REFUND:<orderNo>
        Map<String, Object> qualification = jdbc.queryForMap(
                "SELECT status, reason_code FROM seckill_qualification WHERE qualification_id = ?",
                fixture.qualificationId());
        assertEquals(4, ((Number) qualification.get("status")).intValue());
        assertEquals("REFUNDED", qualification.get("reason_code"));
        Map<String, Object> ledger = jdbc.queryForMap(
                "SELECT biz_type, product_delta, carve_delta FROM seckill_stock_ledger WHERE idem_key = ?",
                "REFUND:" + fixture.orderNo());
        assertEquals("REFUND_RETURN", ledger.get("biz_type"));
        assertEquals(1, ((Number) ledger.get("product_delta")).intValue());
        assertEquals(-1, ((Number) ledger.get("carve_delta")).intValue());
        assertEquals(1, outboxCount(fixture.orderNo(), "order.refunded"));

        // 售后摘要：已退款、无进行中售后
        OrdersVO detail = ordersService.getOrderDetail(fixture.orderNo(), USER_ID);
        assertEquals("已取消", detail.getStatus());
        assertEquals(AfterSaleStatus.COMPLETED.name(), detail.getAfterSaleStatus());
        assertEquals("已退款", detail.getAfterSaleStatusText());
        assertFalse(Boolean.TRUE.equals(detail.getAfterSaleActive()));

        // 对账口径：已退款订单不再计入 paidOrders；活动商品不再有 paid 占用量
        assertEquals(0, seckillReconcileRepository.countPaidOrders(fixture.activityId(), fixture.productId()));
        assertEquals(0, seckillReconcileRepository.countPendingOrders(fixture.activityId(), fixture.productId()));

        // 结果查询看到退款终态
        SeckillSubmitVO result = seckillResultService.queryResult(
                fixture.activityId(), fixture.productId(), fixture.qualificationId(), USER_ID);
        assertEquals(SeckillSubmitVO.STATE_FAILED, result.getState());
        assertEquals("REFUNDED", result.getReason());
        assertEquals("订单已退款", result.getMessage());

        // 已取消/已退款订单不可再次申请售后
        BizException again = assertThrows(BizException.class,
                () -> afterSaleService.apply(applyDto(fixture, AfterSaleType.REFUND_ONLY.name()), USER_ID, "sk-" + System.nanoTime()));
        assertEquals(ErrorCode.AFTER_SALE_NOT_ALLOWED, again.getErrorCode());

        // 退款领域服务重复调用幂等：不重复加库存、不重复写台账
        int stockBefore = ((Number) product(fixture).get("stock")).intValue();
        seckillRefundService.refundPaidOrderForAfterSale(
                fixture.orderNo(), USER_ID, ticket.getTicketNo(), "重复审批");
        assertEquals(stockBefore, ((Number) product(fixture).get("stock")).intValue());
        assertEquals(1, outboxCount(fixture.orderNo(), "order.refunded"));
    }

    @Test
    void monitorOverviewReturnsGaugesCountersAndAlerts() {
        SeckillMonitorOverviewVO overview = seckillMonitorService.overview();
        assertNotNull(overview.getGeneratedAt());
        assertNotNull(overview.getCounters());
        assertNotNull(overview.getAlerts());
        assertTrue(overview.getActiveActivities() >= -1);
        assertTrue(overview.getPendingPaymentOrders() >= -1);
    }

    @Test
    void adminActivityListReturnsPagedProductsWithoutTouchingRedis() {
        Fixture fixture = createPaidFixture();
        PageResult<SeckillActivityAdminVO> page = seckillAdminService.listActivities(
                1, 10, "1", "秒杀售后测试活动");
        assertTrue(page.getTotal() >= 1);
        assertEquals(1, page.getPage());
        assertEquals(10, page.getSize());
        SeckillActivityAdminVO activity = page.getItems().stream()
                .filter(a -> a.getId() == fixture.activityId())
                .findFirst().orElseThrow();
        assertEquals(1, activity.getStatus());
        assertEquals(1, activity.getProducts().size());
        SeckillActivityProductAdminVO product = activity.getProducts().get(0);
        assertEquals(fixture.productId(), product.getProductId());
        assertEquals("默认", product.getProductSpec());
        assertEquals(10, product.getProductStock());
        assertNotNull(product.getProductName());
        // 列表不读取 Redis，避免 Redis 故障拖慢管理列表；详情页才读取活动池库存
        org.junit.jupiter.api.Assertions.assertNull(product.getRedisPoolStock());

        BizException invalid = assertThrows(BizException.class,
                () -> seckillAdminService.listActivities(1, 10, "invalid", null));
        assertEquals(ErrorCode.COMMON_ERROR, invalid.getErrorCode());
    }

    @Test
    void seckillCompletedOrderRefundOnlyAllowedButReturnRefundRejected() {
        Fixture fixture = createFixture("已完成", true, true, LocalDateTime.now().minusHours(2));
        BizException returnRefund = assertThrows(BizException.class,
                () -> afterSaleService.apply(applyDto(fixture, AfterSaleType.RETURN_REFUND.name()), USER_ID, "sk-" + System.nanoTime()));
        assertEquals(ErrorCode.AFTER_SALE_NOT_ALLOWED, returnRefund.getErrorCode());

        AfterSaleTicketVO ticket = afterSaleService.apply(
                applyDto(fixture, AfterSaleType.REFUND_ONLY.name()), USER_ID, "sk-" + System.nanoTime());
        AfterSaleTicketVO approved = afterSaleService.approve(ticket.getTicketNo(), null, 1L);
        assertEquals(AfterSaleStatus.COMPLETED.name(), approved.getStatus());
        assertEquals("已取消", jdbc.queryForObject(
                "SELECT status FROM orders WHERE id = ?", String.class, fixture.orderId()));
        assertEquals(11, ((Number) product(fixture).get("stock")).intValue());
        assertEquals(19, ((Number) product(fixture).get("sales")).intValue());
    }
}
