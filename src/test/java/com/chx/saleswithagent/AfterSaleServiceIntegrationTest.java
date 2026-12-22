package com.chx.saleswithagent;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.AfterSaleStatus;
import com.chx.saleswithagent.Constant.AfterSaleType;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.AfterSaleApplyDTO;
import com.chx.saleswithagent.DTO.AfterSaleItemDTO;
import com.chx.saleswithagent.DTO.AfterSalePrecheckDTO;
import com.chx.saleswithagent.DTO.AfterSalePrecheckItemDTO;
import com.chx.saleswithagent.DTO.AfterSaleReturnShipmentDTO;
import com.chx.saleswithagent.Service.AfterSaleService;
import com.chx.saleswithagent.Service.OrdersService;
import com.chx.saleswithagent.VO.AfterSalePrecheckItemVO;
import com.chx.saleswithagent.VO.AfterSalePrecheckVO;
import com.chx.saleswithagent.VO.AfterSaleTicketVO;
import com.chx.saleswithagent.VO.OrdersVO;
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
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 售后服务集成测试（使用本机 MySQL saleswithagent 库，测试方法 @Transactional 回滚）。
 * 不依赖 Redis/Kafka，也不启动 Web 容器；验证资格规则、幂等、状态机、库存/销量/订单副作用。
 */
@SpringBootTest
@Transactional
class AfterSaleServiceIntegrationTest {

    private static final long USER_ID = 900001L;

    @Resource
    private JdbcTemplate jdbc;
    @Resource
    private AfterSaleService afterSaleService;
    @Resource
    private OrdersService ordersService;

    private record OrderFixture(long orderId, long orderItemId, long productId, String orderNo) {
    }

    private OrderFixture createOrder(String status, LocalDateTime receiveTime,
                                     BigDecimal price, int quantity, BigDecimal discount) {
        String productName = "售后测试商品" + System.nanoTime();
        KeyHolder productKey = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO products (name, spec, category, price, sales, stock) VALUES (?, ?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, productName);
            ps.setString(2, "默认");
            ps.setString(3, "耳机");
            ps.setBigDecimal(4, price);
            ps.setInt(5, 20);
            ps.setInt(6, 10);
            return ps;
        }, productKey);
        long productId = productKey.getKey().longValue();

        BigDecimal itemAmount = price.multiply(BigDecimal.valueOf(quantity));
        BigDecimal payAmount = itemAmount.subtract(discount);
        String orderNo = "ASTEST" + System.nanoTime();
        KeyHolder orderKey = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO orders (order_no, user_id, status, order_type, item_amount, ship_fee, discount, " +
                            "pay_amount, address_snapshot, stock_deducted, sales_counted, created_at, receive_time) " +
                            "VALUES (?, ?, ?, 0, ?, 0, ?, ?, '{}', 1, 1, NOW(), ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, orderNo);
            ps.setLong(2, USER_ID);
            ps.setString(3, status);
            ps.setBigDecimal(4, itemAmount);
            ps.setBigDecimal(5, discount);
            ps.setBigDecimal(6, payAmount);
            ps.setTimestamp(7, receiveTime == null ? null : Timestamp.valueOf(receiveTime));
            return ps;
        }, orderKey);
        long orderId = orderKey.getKey().longValue();

        KeyHolder itemKey = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO order_items (order_id, product_id, product_name, spec, price, quantity) " +
                            "VALUES (?, ?, ?, '默认', ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, orderId);
            ps.setLong(2, productId);
            ps.setString(3, productName);
            ps.setBigDecimal(4, price);
            ps.setInt(5, quantity);
            return ps;
        }, itemKey);
        long orderItemId = itemKey.getKey().longValue();
        return new OrderFixture(orderId, orderItemId, productId, orderNo);
    }

    private AfterSaleApplyDTO applyDto(OrderFixture fixture, String type, int quantity) {
        AfterSaleItemDTO item = new AfterSaleItemDTO();
        item.setOrderItemId(fixture.orderItemId());
        item.setQuantity(quantity);
        AfterSaleApplyDTO dto = new AfterSaleApplyDTO();
        dto.setOrderNo(fixture.orderNo());
        dto.setAfterSaleType(type);
        dto.setItems(List.of(item));
        dto.setReasonCode("NOT_WANTED");
        dto.setReasonText("测试售后");
        dto.setSelfReportedFacts(Map.of("itemOpened", false, "qualityIssue", false, "description", "包装未拆"));
        return dto;
    }

    private String key() {
        return "test-" + System.nanoTime() + "-" + ThreadLocalRandom.current().nextInt(1000);
    }

    private Map<String, Object> product(OrderFixture fixture) {
        return jdbc.queryForMap("SELECT stock, sales FROM products WHERE id = ?", fixture.productId());
    }

    private String orderStatus(String orderNo) {
        return jdbc.queryForObject("SELECT status FROM orders WHERE order_no = ?", String.class, orderNo);
    }

    private void assertAfterSaleSummary(OrdersVO order, String status, String text,
                                        String type, String ticketNo, boolean active) {
        assertEquals(status, order.getAfterSaleStatus());
        assertEquals(text, order.getAfterSaleStatusText());
        assertEquals(type, order.getAfterSaleType());
        assertEquals(ticketNo, order.getAfterSaleTicketNo());
        assertEquals(active, order.getAfterSaleActive());
    }

    @Test
    void pendingShipRefundFlowCompletesAndRestoresOrder() {
        OrderFixture fixture = createOrder("待发货", null, new BigDecimal("100.00"), 2, new BigDecimal("10.00"));
        AfterSaleApplyDTO dto = applyDto(fixture, AfterSaleType.REFUND_ONLY.name(), 2);

        // 幂等键重放返回同一张售后单
        String idemKey = key();
        AfterSaleTicketVO first = afterSaleService.apply(dto, USER_ID, idemKey);
        AfterSaleTicketVO replay = afterSaleService.apply(dto, USER_ID, idemKey);
        assertEquals(first.getTicketNo(), replay.getTicketNo());
        assertEquals(AfterSaleStatus.PENDING_REVIEW.name(), first.getStatus());
        assertEquals(0, new BigDecimal("190.00").compareTo(first.getApplyAmount()));
        assertEquals(1, first.getItems().size());
        assertNotNull(first.getPolicyVersion());
        assertTrue(first.getTicketNo().startsWith("AS"));
        assertEquals("包装未拆", first.getSelfReportedFacts().get("description"));

        // 订单摘要：履约状态仍为待发货，但售后状态已更新（列表/详情同源）
        OrdersVO pendingDetail = ordersService.getOrderDetail(fixture.orderNo(), USER_ID);
        assertEquals("待发货", pendingDetail.getStatus());
        assertAfterSaleSummary(pendingDetail, AfterSaleStatus.PENDING_REVIEW.name(),
                "售后待审核", AfterSaleType.REFUND_ONLY.name(), first.getTicketNo(), true);
        OrdersVO pendingListItem = ordersService.getOrders(USER_ID, null).stream()
                .filter(o -> fixture.orderNo().equals(o.getOrderNo())).findFirst().orElseThrow();
        assertAfterSaleSummary(pendingListItem, AfterSaleStatus.PENDING_REVIEW.name(),
                "售后待审核", AfterSaleType.REFUND_ONLY.name(), first.getTicketNo(), true);

        // 审核通过：模拟退款完成 + 订单取消 + 库存/销量回补；订单摘要更新为已退款/无进行中售后
        AfterSaleTicketVO approved = afterSaleService.approve(first.getTicketNo(), null, 1L);
        assertEquals(AfterSaleStatus.COMPLETED.name(), approved.getStatus());
        assertNotNull(approved.getRefundedAt());
        assertEquals(0, approved.getApplyAmount().compareTo(approved.getRefundAmount()));
        assertEquals("已取消", orderStatus(fixture.orderNo()));
        OrdersVO approvedOrder = ordersService.getOrderDetail(fixture.orderNo(), USER_ID);
        assertEquals("已取消", approvedOrder.getStatus());
        assertAfterSaleSummary(approvedOrder, AfterSaleStatus.COMPLETED.name(),
                "已退款", AfterSaleType.REFUND_ONLY.name(), first.getTicketNo(), false);
        Map<String, Object> product = product(fixture);
        assertEquals(12, ((Number) product.get("stock")).intValue());
        assertEquals(18, ((Number) product.get("sales")).intValue());

        // 已取消订单再次申请售后 → 规则不允许
        BizException notAllowed = assertThrows(BizException.class,
                () -> afterSaleService.apply(dto, USER_ID, key()));
        assertEquals(ErrorCode.AFTER_SALE_NOT_ALLOWED, notAllowed.getErrorCode());
        assertEquals("不好意思，不允许退货", notAllowed.getMessage());
    }

    @Test
    void duplicateActiveAfterSaleRejected() {
        OrderFixture fixture = createOrder("待发货", null, new BigDecimal("100.00"), 1, BigDecimal.ZERO);
        AfterSaleApplyDTO dto = applyDto(fixture, AfterSaleType.REFUND_ONLY.name(), 1);
        afterSaleService.apply(dto, USER_ID, key());
        BizException duplicate = assertThrows(BizException.class,
                () -> afterSaleService.apply(dto, USER_ID, key()));
        assertEquals(ErrorCode.AFTER_SALE_DUPLICATED, duplicate.getErrorCode());
    }

    @Test
    void cancelOrderRejectedWhileAfterSaleActive() {
        OrderFixture fixture = createOrder("待发货", null, new BigDecimal("50.00"), 1, BigDecimal.ZERO);
        AfterSaleTicketVO ticket = afterSaleService.apply(
                applyDto(fixture, AfterSaleType.REFUND_ONLY.name(), 1), USER_ID, key());
        BizException ex = assertThrows(BizException.class,
                () -> ordersService.cancelOrders(fixture.orderNo(), USER_ID));
        assertEquals(ErrorCode.AFTER_SALE_IN_PROGRESS, ex.getErrorCode());
        assertEquals(AfterSaleStatus.PENDING_REVIEW.name(), ticket.getStatus());
    }

    @Test
    void pendingOrderReturnRefundNotAllowed() {
        OrderFixture fixture = createOrder("待发货", null, new BigDecimal("50.00"), 2, BigDecimal.ZERO);
        BizException wrongType = assertThrows(BizException.class,
                () -> afterSaleService.apply(applyDto(fixture, AfterSaleType.RETURN_REFUND.name(), 2), USER_ID, key()));
        assertEquals(ErrorCode.AFTER_SALE_NOT_ALLOWED, wrongType.getErrorCode());
    }

    @Test
    void pendingOrderPartialQuantityNotAllowed() {
        OrderFixture fixture = createOrder("待发货", null, new BigDecimal("50.00"), 2, BigDecimal.ZERO);
        BizException partial = assertThrows(BizException.class,
                () -> afterSaleService.apply(applyDto(fixture, AfterSaleType.REFUND_ONLY.name(), 1), USER_ID, key()));
        assertEquals(ErrorCode.AFTER_SALE_ITEM_INVALID, partial.getErrorCode());
    }

    @Test
    void completedOrderReturnRefundFlow() {
        LocalDateTime receiveTime = LocalDateTime.now().minusDays(1);
        OrderFixture fixture = createOrder("已完成", receiveTime, new BigDecimal("100.00"), 2, BigDecimal.ZERO);
        AfterSaleTicketVO created = afterSaleService.apply(
                applyDto(fixture, AfterSaleType.RETURN_REFUND.name(), 1), USER_ID, key());
        assertEquals(0, new BigDecimal("100.00").compareTo(created.getApplyAmount()));
        assertAfterSaleSummary(ordersService.getOrderDetail(fixture.orderNo(), USER_ID),
                AfterSaleStatus.PENDING_REVIEW.name(), "售后待审核",
                AfterSaleType.RETURN_REFUND.name(), created.getTicketNo(), true);

        AfterSaleTicketVO approved = afterSaleService.approve(created.getTicketNo(), null, 1L);
        assertEquals(AfterSaleStatus.APPROVED.name(), approved.getStatus());
        assertNull(approved.getRefundedAt());
        assertAfterSaleSummary(ordersService.getOrderDetail(fixture.orderNo(), USER_ID),
                AfterSaleStatus.APPROVED.name(), "退货待寄回",
                AfterSaleType.RETURN_REFUND.name(), created.getTicketNo(), true);

        AfterSaleReturnShipmentDTO shipment = new AfterSaleReturnShipmentDTO();
        shipment.setReturnCompany("顺丰速运");
        shipment.setReturnTrackingNo("SF1234567890");
        AfterSaleTicketVO returning = afterSaleService.submitReturnShipment(USER_ID, created.getTicketNo(), shipment);
        assertEquals(AfterSaleStatus.RETURNING.name(), returning.getStatus());
        assertEquals("SF1234567890", returning.getReturnTrackingNo());
        assertAfterSaleSummary(ordersService.getOrderDetail(fixture.orderNo(), USER_ID),
                AfterSaleStatus.RETURNING.name(), "退货中",
                AfterSaleType.RETURN_REFUND.name(), created.getTicketNo(), true);

        AfterSaleTicketVO completed = afterSaleService.confirmReturn(created.getTicketNo(), null, 1L);
        assertEquals(AfterSaleStatus.COMPLETED.name(), completed.getStatus());
        assertNotNull(completed.getRefundedAt());
        assertEquals("已完成", orderStatus(fixture.orderNo()));
        assertAfterSaleSummary(ordersService.getOrderDetail(fixture.orderNo(), USER_ID),
                AfterSaleStatus.COMPLETED.name(), "已退货退款",
                AfterSaleType.RETURN_REFUND.name(), created.getTicketNo(), false);
        Map<String, Object> product = product(fixture);
        // 此前 10/20，退货 1 件：库存 +1，销量 -1
        assertEquals(11, ((Number) product.get("stock")).intValue());
        assertEquals(19, ((Number) product.get("sales")).intValue());
    }

    @Test
    void completedOrderMultiplePartialReturnRefundsRespectCumulativeQuantity() {
        OrderFixture fixture = createOrder("已完成", LocalDateTime.now().minusHours(1),
                new BigDecimal("50.00"), 2, BigDecimal.ZERO);

        // 第一笔部分退货退款：退回 1 件，订单仍为已完成，摘要显示已退货退款
        AfterSaleTicketVO first = afterSaleService.apply(
                applyDto(fixture, AfterSaleType.RETURN_REFUND.name(), 1), USER_ID, key());
        afterSaleService.approve(first.getTicketNo(), null, 1L);
        AfterSaleReturnShipmentDTO shipment1 = new AfterSaleReturnShipmentDTO();
        shipment1.setReturnCompany("顺丰速运");
        shipment1.setReturnTrackingNo("SF-PARTIAL-1");
        afterSaleService.submitReturnShipment(USER_ID, first.getTicketNo(), shipment1);
        AfterSaleTicketVO completed1 = afterSaleService.confirmReturn(first.getTicketNo(), null, 1L);
        assertEquals(AfterSaleStatus.COMPLETED.name(), completed1.getStatus());
        OrdersVO afterFirst = ordersService.getOrderDetail(fixture.orderNo(), USER_ID);
        assertEquals("已完成", afterFirst.getStatus());
        assertAfterSaleSummary(afterFirst, AfterSaleStatus.COMPLETED.name(), "已退货退款",
                AfterSaleType.RETURN_REFUND.name(), first.getTicketNo(), false);
        Map<String, Object> productAfterFirst = product(fixture);
        assertEquals(11, ((Number) productAfterFirst.get("stock")).intValue());
        assertEquals(19, ((Number) productAfterFirst.get("sales")).intValue());

        // 第二笔：剩余 1 件应允许再次申请并完成（累计数量 1+1=2）
        AfterSaleTicketVO second = afterSaleService.apply(
                applyDto(fixture, AfterSaleType.RETURN_REFUND.name(), 1), USER_ID, key());
        assertEquals(AfterSaleStatus.PENDING_REVIEW.name(), second.getStatus());
        assertAfterSaleSummary(ordersService.getOrderDetail(fixture.orderNo(), USER_ID),
                AfterSaleStatus.PENDING_REVIEW.name(), "售后待审核",
                AfterSaleType.RETURN_REFUND.name(), second.getTicketNo(), true);
        afterSaleService.approve(second.getTicketNo(), null, 1L);
        AfterSaleReturnShipmentDTO shipment2 = new AfterSaleReturnShipmentDTO();
        shipment2.setReturnCompany("顺丰速运");
        shipment2.setReturnTrackingNo("SF-PARTIAL-2");
        afterSaleService.submitReturnShipment(USER_ID, second.getTicketNo(), shipment2);
        AfterSaleTicketVO completed2 = afterSaleService.confirmReturn(second.getTicketNo(), null, 1L);
        assertEquals(AfterSaleStatus.COMPLETED.name(), completed2.getStatus());
        Map<String, Object> productAfterSecond = product(fixture);
        assertEquals(12, ((Number) productAfterSecond.get("stock")).intValue());
        assertEquals(18, ((Number) productAfterSecond.get("sales")).intValue());
        assertAfterSaleSummary(ordersService.getOrderDetail(fixture.orderNo(), USER_ID),
                AfterSaleStatus.COMPLETED.name(), "已退货退款",
                AfterSaleType.RETURN_REFUND.name(), second.getTicketNo(), false);

        // 第三笔：累计已退 2/2，再申请 1 件必须被累计数量校验拒绝
        BizException cumulative = assertThrows(BizException.class,
                () -> afterSaleService.apply(
                        applyDto(fixture, AfterSaleType.RETURN_REFUND.name(), 1), USER_ID, key()));
        assertEquals(ErrorCode.AFTER_SALE_ITEM_INVALID, cumulative.getErrorCode());
    }

    @Test
    void completedOrderRefundOnlyDoesNotTouchStockOrOrderStatus() {
        OrderFixture fixture = createOrder("已完成", LocalDateTime.now().minusHours(2),
                new BigDecimal("80.00"), 1, BigDecimal.ZERO);
        AfterSaleTicketVO created = afterSaleService.apply(
                applyDto(fixture, AfterSaleType.REFUND_ONLY.name(), 1), USER_ID, key());
        AfterSaleTicketVO approved = afterSaleService.approve(created.getTicketNo(), null, 1L);
        assertEquals(AfterSaleStatus.COMPLETED.name(), approved.getStatus());
        assertEquals("已完成", orderStatus(fixture.orderNo()));
        assertAfterSaleSummary(ordersService.getOrderDetail(fixture.orderNo(), USER_ID),
                AfterSaleStatus.COMPLETED.name(), "已退款",
                AfterSaleType.REFUND_ONLY.name(), created.getTicketNo(), false);
        Map<String, Object> product = product(fixture);
        assertEquals(10, ((Number) product.get("stock")).intValue());
        assertEquals(20, ((Number) product.get("sales")).intValue());
    }

    @Test
    void activeAfterSaleSummaryClearedAfterUserCancel() {
        OrderFixture fixture = createOrder("待发货", null, new BigDecimal("50.00"), 1, BigDecimal.ZERO);
        AfterSaleTicketVO ticket = afterSaleService.apply(
                applyDto(fixture, AfterSaleType.REFUND_ONLY.name(), 1), USER_ID, key());
        AfterSaleTicketVO cancelled = afterSaleService.cancelMine(USER_ID, ticket.getTicketNo());
        assertEquals(AfterSaleStatus.CANCELLED.name(), cancelled.getStatus());

        OrdersVO detail = ordersService.getOrderDetail(fixture.orderNo(), USER_ID);
        assertNull(detail.getAfterSaleStatus());
        assertNull(detail.getAfterSaleStatusText());
        assertNull(detail.getAfterSaleTicketNo());
        assertEquals(false, detail.getAfterSaleActive());
    }

    @Test
    void shipOrderRejectedWhileAfterSaleActive() {
        OrderFixture fixture = createOrder("待发货", null, new BigDecimal("50.00"), 1, BigDecimal.ZERO);
        afterSaleService.apply(applyDto(fixture, AfterSaleType.REFUND_ONLY.name(), 1), USER_ID, key());
        BizException ex = assertThrows(BizException.class, () -> ordersService.shipOrders(fixture.orderNo()));
        assertEquals(ErrorCode.AFTER_SALE_IN_PROGRESS, ex.getErrorCode());
        assertEquals("订单存在进行中的售后，暂不能发货", ex.getMessage());
    }

    @Test
    void receiveOrderRejectedWhileAfterSaleActive() {
        OrderFixture fixture = createOrder("待收货", null, new BigDecimal("50.00"), 1, BigDecimal.ZERO);
        afterSaleService.apply(applyDto(fixture, AfterSaleType.REFUND_ONLY.name(), 1), USER_ID, key());
        BizException ex = assertThrows(BizException.class,
                () -> ordersService.receiveOrders(fixture.orderNo(), USER_ID));
        assertEquals(ErrorCode.AFTER_SALE_IN_PROGRESS, ex.getErrorCode());
        assertEquals("订单存在进行中的售后，暂不能确认收货", ex.getMessage());
    }

    @Test
    void precheckAutoSelectsFullOrderAndComputesAmount() {
        OrderFixture fixture = createOrder("待发货", null, new BigDecimal("100.00"), 2,
                new BigDecimal("10.00"));
        AfterSalePrecheckDTO dto = new AfterSalePrecheckDTO();
        dto.setOrderNo(fixture.orderNo());
        dto.setAfterSaleType(AfterSaleType.REFUND_ONLY.name());

        AfterSalePrecheckVO vo = afterSaleService.precheck(USER_ID, dto);
        assertEquals("待发货", vo.getStatus());
        assertEquals("eligible", vo.getDecision());
        assertEquals("PENDING_SHIP_REFUND_ELIGIBLE", vo.getReasonCode());
        assertEquals("AS-201", vo.getMatchedRuleId());
        assertEquals("JAVA_RULE_METADATA", vo.getDecisionSource());
        assertEquals(0, vo.getOrderType());
        assertEquals(false, vo.getAfterSaleActive());
        assertEquals(true, vo.getFullOrderRequired());
        assertEquals(false, vo.getItemsProvided());
        assertEquals(true, vo.getFullOrderAutoSelected());
        assertEquals(true, vo.getItemsValid());
        assertNull(vo.getItemErrorCode());
        // 整单 200 - 10 = 190，按整单 payAmount 预检
        assertEquals(0, new BigDecimal("190.00").compareTo(vo.getApplyAmount()));
        assertEquals(0, new BigDecimal("190.00").compareTo(vo.getMaxRefundAmount()));
        assertEquals(1, vo.getItems().size());
        AfterSalePrecheckItemVO item = vo.getItems().get(0);
        assertEquals(2, item.getPurchasedQuantity());
        assertEquals(0, item.getUsedQuantity());
        assertEquals(2, item.getAvailableQuantity());
        assertEquals(2, item.getRequestedQuantity());
        assertEquals(0, new BigDecimal("190.00").compareTo(item.getRefundAmount()));
    }

    @Test
    void precheckPartialItemOnPendingOrderRejected() {
        OrderFixture fixture = createOrder("待发货", null, new BigDecimal("100.00"), 2,
                BigDecimal.ZERO);
        AfterSalePrecheckDTO dto = new AfterSalePrecheckDTO();
        dto.setOrderNo(fixture.orderNo());
        dto.setAfterSaleType(AfterSaleType.REFUND_ONLY.name());
        AfterSalePrecheckItemDTO requested = new AfterSalePrecheckItemDTO();
        requested.setOrderItemId(fixture.orderItemId());
        requested.setQuantity(1);
        dto.setItems(List.of(requested));

        AfterSalePrecheckVO vo = afterSaleService.precheck(USER_ID, dto);
        assertEquals("ineligible", vo.getDecision());
        assertEquals("AFTER_SALE_ITEM_INVALID", vo.getReasonCode());
        assertNull(vo.getMatchedRuleId());
        assertEquals("AS-201", vo.getOrderRuleId());
        assertEquals(true, vo.getFullOrderRequired());
        assertEquals(true, vo.getItemsProvided());
        assertEquals(false, vo.getItemsValid());
        assertEquals(ErrorCode.AFTER_SALE_ITEM_INVALID.getCode(), vo.getItemErrorCode());
        assertTrue(vo.getItemErrorMessage().contains("整单"));
        assertNull(vo.getApplyAmount());
        assertEquals(1, vo.getItems().size());
        assertEquals(1, vo.getItems().get(0).getRequestedQuantity());
        assertNull(vo.getItems().get(0).getRefundAmount());
    }

    @Test
    void precheckCompletedPartialAndCumulativeAvailableQuantity() {
        OrderFixture fixture = createOrder("已完成", LocalDateTime.now().minusHours(1),
                new BigDecimal("50.00"), 2, BigDecimal.ZERO);

        // 未传 items：已完成普通订单不自动整单，返回剩余可退数量与最大可退金额
        AfterSalePrecheckDTO dto = new AfterSalePrecheckDTO();
        dto.setOrderNo(fixture.orderNo());
        dto.setAfterSaleType(AfterSaleType.RETURN_REFUND.name());
        AfterSalePrecheckVO noItems = afterSaleService.precheck(USER_ID, dto);
        assertEquals("eligible", noItems.getDecision());
        assertEquals("COMPLETED_RETURN_REFUND_ELIGIBLE", noItems.getReasonCode());
        assertEquals("AS-203", noItems.getMatchedRuleId());
        assertEquals(false, noItems.getFullOrderRequired());
        assertEquals(false, noItems.getItemsProvided());
        assertEquals(false, noItems.getFullOrderAutoSelected());
        assertNull(noItems.getItemsValid());
        assertNull(noItems.getApplyAmount());
        assertEquals(0, new BigDecimal("100.00").compareTo(noItems.getMaxRefundAmount()));
        assertEquals(2, noItems.getItems().get(0).getAvailableQuantity());

        // 通过 productId 解析订单行并预检退 1 件
        AfterSalePrecheckDTO oneItem = new AfterSalePrecheckDTO();
        oneItem.setOrderNo(fixture.orderNo());
        oneItem.setAfterSaleType(AfterSaleType.RETURN_REFUND.name());
        AfterSalePrecheckItemDTO req = new AfterSalePrecheckItemDTO();
        req.setProductId(fixture.productId());
        req.setQuantity(1);
        oneItem.setItems(List.of(req));
        AfterSalePrecheckVO one = afterSaleService.precheck(USER_ID, oneItem);
        assertEquals(true, one.getItemsValid());
        assertEquals(0, new BigDecimal("50.00").compareTo(one.getApplyAmount()));
        assertEquals(1, one.getItems().get(0).getRequestedQuantity());
        assertEquals(0, new BigDecimal("50.00").compareTo(one.getItems().get(0).getRefundAmount()));

        // 完成一笔部分退货（1 件）后，再预检：可用数量 1、最大可退金额 50
        AfterSaleTicketVO ticket = afterSaleService.apply(
                applyDto(fixture, AfterSaleType.RETURN_REFUND.name(), 1), USER_ID, key());
        afterSaleService.approve(ticket.getTicketNo(), null, 1L);
        AfterSaleReturnShipmentDTO shipment = new AfterSaleReturnShipmentDTO();
        shipment.setReturnCompany("顺丰速运");
        shipment.setReturnTrackingNo("SF-PRECHECK-1");
        afterSaleService.submitReturnShipment(USER_ID, ticket.getTicketNo(), shipment);
        afterSaleService.confirmReturn(ticket.getTicketNo(), null, 1L);

        AfterSalePrecheckVO afterOne = afterSaleService.precheck(USER_ID, dto);
        assertEquals(1, afterOne.getItems().get(0).getUsedQuantity());
        assertEquals(1, afterOne.getItems().get(0).getAvailableQuantity());
        assertEquals(0, new BigDecimal("50.00").compareTo(afterOne.getMaxRefundAmount()));

        AfterSalePrecheckVO oneAfterOne = afterSaleService.precheck(USER_ID, oneItem);
        assertEquals(true, oneAfterOne.getItemsValid());
        assertEquals(0, new BigDecimal("50.00").compareTo(oneAfterOne.getApplyAmount()));

        // 再退 2 件超过剩余可退数量，预检应明确不通过
        AfterSalePrecheckDTO twoItems = new AfterSalePrecheckDTO();
        twoItems.setOrderNo(fixture.orderNo());
        twoItems.setAfterSaleType(AfterSaleType.RETURN_REFUND.name());
        AfterSalePrecheckItemDTO reqTwo = new AfterSalePrecheckItemDTO();
        reqTwo.setProductId(fixture.productId());
        reqTwo.setQuantity(2);
        twoItems.setItems(List.of(reqTwo));
        AfterSalePrecheckVO over = afterSaleService.precheck(USER_ID, twoItems);
        assertEquals("ineligible", over.getDecision());
        assertEquals("AFTER_SALE_ITEM_INVALID", over.getReasonCode());
        assertEquals("AS-203", over.getOrderRuleId());
        assertEquals(false, over.getItemsValid());
        assertEquals(ErrorCode.AFTER_SALE_ITEM_INVALID.getCode(), over.getItemErrorCode());
        assertTrue(over.getItemErrorMessage().contains("超过可申请数量"));
        assertNull(over.getApplyAmount());
    }

    @Test
    void precheckExchangeReturnsJavaRuleMetadataDecision() {
        OrderFixture fixture = createOrder("已完成", LocalDateTime.now().minusHours(1),
                new BigDecimal("60.00"), 1, BigDecimal.ZERO);
        AfterSalePrecheckDTO dto = new AfterSalePrecheckDTO();
        dto.setOrderNo(fixture.orderNo());
        dto.setAfterSaleType("EXCHANGE");

        AfterSalePrecheckVO vo = afterSaleService.precheck(USER_ID, dto);
        assertEquals("ineligible", vo.getDecision());
        assertEquals("TYPE_EXCHANGE_UNSUPPORTED", vo.getReasonCode());
        assertEquals("AS-002", vo.getMatchedRuleId());
        assertEquals("JAVA_RULE_METADATA", vo.getDecisionSource());
        assertEquals("EXCHANGE", vo.getAfterSaleType());
    }

    @Test
    void precheckRejectsOtherUsersOrder() {
        OrderFixture fixture = createOrder("待发货", null, new BigDecimal("50.00"), 1, BigDecimal.ZERO);
        AfterSalePrecheckDTO dto = new AfterSalePrecheckDTO();
        dto.setOrderNo(fixture.orderNo());
        dto.setAfterSaleType(AfterSaleType.REFUND_ONLY.name());
        BizException ex = assertThrows(BizException.class,
                () -> afterSaleService.precheck(900002L, dto));
        assertEquals(ErrorCode.ORDER_NOT_FOUND, ex.getErrorCode());
    }

    @Test
    void completedOrderOverSevenByTwentyFourHoursRejected() {
        OrderFixture fixture = createOrder("已完成", LocalDateTime.now().minusHours(168).minusMinutes(2),
                new BigDecimal("60.00"), 1, BigDecimal.ZERO);
        BizException ex = assertThrows(BizException.class,
                () -> afterSaleService.apply(applyDto(fixture, AfterSaleType.RETURN_REFUND.name(), 1), USER_ID, key()));
        assertEquals(ErrorCode.AFTER_SALE_NOT_ALLOWED, ex.getErrorCode());
        assertEquals("不好意思，不允许退货", ex.getMessage());
    }

    @Test
    void completedOrderWithinBoundaryAllowed() {
        OrderFixture fixture = createOrder("已完成", LocalDateTime.now().minusHours(167),
                new BigDecimal("60.00"), 1, BigDecimal.ZERO);
        AfterSaleTicketVO ticket = afterSaleService.apply(
                applyDto(fixture, AfterSaleType.RETURN_REFUND.name(), 1), USER_ID, key());
        assertEquals(AfterSaleStatus.PENDING_REVIEW.name(), ticket.getStatus());
    }
}
