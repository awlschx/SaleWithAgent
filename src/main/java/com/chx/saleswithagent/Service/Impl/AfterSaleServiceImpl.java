package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Common.TraceContext;
import com.chx.saleswithagent.Constant.AfterSaleStatus;
import com.chx.saleswithagent.Constant.AfterSaleType;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.AfterSaleApplyDTO;
import com.chx.saleswithagent.DTO.AfterSaleItemDTO;
import com.chx.saleswithagent.DTO.AfterSaleReturnShipmentDTO;
import com.chx.saleswithagent.DTO.AfterSaleReviewDTO;
import com.chx.saleswithagent.Entity.AfterSaleItemEntity;
import com.chx.saleswithagent.Entity.AfterSaleLogEntity;
import com.chx.saleswithagent.Entity.AfterSaleTicketEntity;
import com.chx.saleswithagent.Entity.OrdersEntity;
import com.chx.saleswithagent.Entity.OrdersItemsEntity;
import com.chx.saleswithagent.Repository.AfterSaleRepository;
import com.chx.saleswithagent.Repository.OrdersRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Service.AfterSaleService;
import com.chx.saleswithagent.Service.SeckillRefundService;
import com.chx.saleswithagent.VO.AfterSaleItemVO;
import com.chx.saleswithagent.VO.AfterSaleTicketVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 售后核心领域服务（v1 口径）：
 * - 普通订单：仅退款/退货退款；待发货/待收货无时间限制、只支持整单仅退款；
 *   已完成在 receive_time + 7×24h 内支持仅退款与退货退款；
 * - 秒杀订单：已支付后仅支持整单仅退款（不接退货流程）；退款走 SeckillRefundService，
 *   库存回商品库存、资格 status=4 不恢复、写 REFUND_RETURN 台账与 order.refunded；
 * - 规则未命中统一抛 AFTER_SALE_NOT_ALLOWED（"不好意思，不允许退货"）；
 * - 真实退款为模拟：审核通过即记录退款完成，不接支付渠道；
 * - 普通订单待发货/待收货仅退款完成时复用订单取消的领域副作用（库存/销量/优惠券/订单状态/Outbox）。
 */
@Service
@Slf4j
public class AfterSaleServiceImpl implements AfterSaleService {

    private static final int DEFAULT_PAGE_SIZE = 10;
    private static final int MAX_PAGE_SIZE = 50;
    private static final long RECEIVE_WINDOW_HOURS = 7L * 24L;
    private static final int MAX_FACTS_JSON_LENGTH = 4096;
    private static final DateTimeFormatter TICKET_NO_TIME =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");

    @Resource
    private OrdersRepository ordersRepository;
    @Resource
    private AfterSaleRepository afterSaleRepository;
    @Resource
    private SeckillRefundService seckillRefundService;
    @Resource
    private ObjectMapper objectMapper;

    @Value("${app.after-sale.policy-version:2026-12-21.1}")
    private String policyVersion;

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AfterSaleTicketVO apply(AfterSaleApplyDTO dto, Long userId, String idempotencyKey) {
        if (dto == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "售后申请参数不能为空");
        }
        String idemKey = normalizeIdempotencyKey(idempotencyKey);
        if (idemKey == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "缺少 Idempotency-Key");
        }
        AfterSaleTicketEntity existing = afterSaleRepository.findByIdempotencyKey(userId, idemKey);
        if (existing != null) {
            return toVO(existing);
        }

        String orderNo = trimToNull(dto.getOrderNo());
        if (orderNo == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "缺少订单号");
        }
        AfterSaleType type = AfterSaleType.parse(dto.getAfterSaleType());
        if (type == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "售后类型不合法");
        }
        String reasonCode = limitLength(dto.getReasonCode(), 32, "原因编码");
        String reasonText = limitLength(dto.getReasonText(), 500, "原因说明");
        String factsJson = serializeFacts(dto.getSelfReportedFacts());
        if (dto.getItems() == null || dto.getItems().isEmpty()) {
            throw new BizException(ErrorCode.AFTER_SALE_ITEM_INVALID, "请选择售后商品");
        }

        // 锁定订单行：与取消订单、重复提交同一订单的售后申请串行化
        OrdersEntity order = ordersRepository.lockOrder(orderNo, userId);
        if (order == null) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在或无权查看");
        }
        // 锁定后二次检查幂等键，覆盖并发重复提交
        existing = afterSaleRepository.findByIdempotencyKey(userId, idemKey);
        if (existing != null) {
            return toVO(existing);
        }

        // 秒杀订单：已支付后支持整单仅退款（不退换货）；退款后资格不恢复、不可再次购买
        boolean seckill = Integer.valueOf(OrdersRepository.ORDER_TYPE_SECKILL).equals(order.getOrderType());
        String orderStatus = order.getStatus();
        boolean pendingShip = OrdersRepository.STATUS_PENDING_SHIP.equals(orderStatus);
        boolean shipped = OrdersRepository.STATUS_SHIPPED.equals(orderStatus);
        boolean done = OrdersRepository.STATUS_DONE.equals(orderStatus);
        boolean doneInWindow = done && order.getReceiveTime() != null
                && !LocalDateTime.now().isAfter(order.getReceiveTime().plusHours(RECEIVE_WINDOW_HOURS));
        if (!(pendingShip || shipped || doneInWindow)) {
            throw new BizException(ErrorCode.AFTER_SALE_NOT_ALLOWED, ErrorCode.AFTER_SALE_NOT_ALLOWED.getMessage());
        }
        if ((pendingShip || shipped) && type != AfterSaleType.REFUND_ONLY) {
            throw new BizException(ErrorCode.AFTER_SALE_NOT_ALLOWED, ErrorCode.AFTER_SALE_NOT_ALLOWED.getMessage());
        }
        if (seckill) {
            if (type != AfterSaleType.REFUND_ONLY) {
                throw new BizException(ErrorCode.AFTER_SALE_NOT_ALLOWED, "秒杀订单仅支持仅退款");
            }
            if (order.getPaidAt() == null) {
                throw new BizException(ErrorCode.AFTER_SALE_NOT_ALLOWED, "秒杀订单尚未支付，不能申请售后");
            }
        }
        if (afterSaleRepository.countActiveByOrderNo(orderNo) > 0) {
            throw new BizException(ErrorCode.AFTER_SALE_DUPLICATED);
        }

        Map<Long, OrdersItemsEntity> orderItems = new LinkedHashMap<>();
        for (OrdersItemsEntity item : ordersRepository.getOrdersItems(List.of(order.getId()))
                .getOrDefault(order.getId(), List.of())) {
            if (item.getOrderItemId() != null) {
                orderItems.put(item.getOrderItemId(), item);
            }
        }
        if (orderItems.isEmpty()) {
            throw new BizException(ErrorCode.AFTER_SALE_ITEM_INVALID, "订单商品明细为空，无法申请售后");
        }

        Map<Long, Integer> requested = new LinkedHashMap<>();
        for (AfterSaleItemDTO item : dto.getItems()) {
            if (item == null || item.getOrderItemId() == null
                    || item.getQuantity() == null || item.getQuantity() <= 0) {
                throw new BizException(ErrorCode.AFTER_SALE_ITEM_INVALID);
            }
            if (!orderItems.containsKey(item.getOrderItemId())) {
                throw new BizException(ErrorCode.AFTER_SALE_ITEM_INVALID);
            }
            if (requested.put(item.getOrderItemId(), item.getQuantity()) != null) {
                throw new BizException(ErrorCode.AFTER_SALE_ITEM_INVALID, "售后商品不能重复");
            }
        }

        // 秒杀已签收订单也只支持整单仅退款；普通订单已完成允许部分/退货退款
        boolean fullOrder = seckill || !done;
        if (fullOrder) {
            if (requested.size() != orderItems.size()) {
                throw new BizException(ErrorCode.AFTER_SALE_ITEM_INVALID, "未发货/待收货订单仅支持整单申请仅退款");
            }
            for (OrdersItemsEntity oi : orderItems.values()) {
                Integer q = requested.get(oi.getOrderItemId());
                if (q == null || !q.equals(oi.getQuantity())) {
                    throw new BizException(ErrorCode.AFTER_SALE_ITEM_INVALID, "未发货/待收货订单仅支持整单申请仅退款");
                }
            }
        } else {
            Map<Long, Integer> used = afterSaleRepository.getUsedQuantitiesByOrderItem(orderNo);
            for (Map.Entry<Long, Integer> entry : requested.entrySet()) {
                OrdersItemsEntity oi = orderItems.get(entry.getKey());
                int usedQty = used.getOrDefault(entry.getKey(), 0);
                if (usedQty + entry.getValue() > oi.getQuantity()) {
                    throw new BizException(ErrorCode.AFTER_SALE_ITEM_INVALID, "售后数量超过可申请数量");
                }
            }
        }

        List<OrdersItemsEntity> allLines = new ArrayList<>(orderItems.values());
        List<BigDecimal> weights = allLines.stream().map(this::lineGross).toList();
        Map<Long, BigDecimal> lineRefund = new LinkedHashMap<>();
        BigDecimal applyAmount;
        if (fullOrder) {
            BigDecimal payAmount = order.getPayAmount() == null ? BigDecimal.ZERO : order.getPayAmount();
            List<BigDecimal> shares = allocate(payAmount, weights);
            for (int i = 0; i < allLines.size(); i++) {
                lineRefund.put(allLines.get(i).getOrderItemId(), shares.get(i));
            }
            applyAmount = payAmount.setScale(2, RoundingMode.HALF_DOWN);
        } else {
            BigDecimal discount = order.getDiscount() == null ? BigDecimal.ZERO : order.getDiscount();
            List<BigDecimal> discountShares = allocate(discount, weights);
            BigDecimal sum = BigDecimal.ZERO;
            for (int i = 0; i < allLines.size(); i++) {
                OrdersItemsEntity oi = allLines.get(i);
                Integer q = requested.get(oi.getOrderItemId());
                if (q == null) {
                    continue;
                }
                BigDecimal net = lineGross(oi).subtract(discountShares.get(i));
                if (net.signum() < 0) {
                    net = BigDecimal.ZERO;
                }
                BigDecimal refund = net.multiply(BigDecimal.valueOf(q))
                        .divide(BigDecimal.valueOf(oi.getQuantity()), 2, RoundingMode.HALF_DOWN);
                lineRefund.put(oi.getOrderItemId(), refund);
                sum = sum.add(refund);
            }
            applyAmount = sum.setScale(2, RoundingMode.HALF_DOWN);
        }

        List<AfterSaleItemEntity> itemEntities = new ArrayList<>();
        for (Map.Entry<Long, Integer> entry : requested.entrySet()) {
            OrdersItemsEntity oi = orderItems.get(entry.getKey());
            AfterSaleItemEntity item = new AfterSaleItemEntity();
            item.setOrderItemId(oi.getOrderItemId());
            item.setProductId(oi.getProductId());
            item.setProductName(oi.getProductName());
            item.setSpec(oi.getSpec());
            item.setPrice(oi.getPrice());
            item.setQuantity(entry.getValue());
            item.setRefundAmount(lineRefund.getOrDefault(entry.getKey(), BigDecimal.ZERO));
            itemEntities.add(item);
        }

        AfterSaleTicketEntity ticket = new AfterSaleTicketEntity();
        ticket.setUserId(userId);
        ticket.setOrderNo(orderNo);
        ticket.setAfterSaleType(type.name());
        ticket.setStatus(AfterSaleStatus.PENDING_REVIEW.name());
        ticket.setReasonCode(reasonCode);
        ticket.setReasonText(reasonText);
        ticket.setSelfReportedFacts(factsJson);
        ticket.setApplyAmount(applyAmount);
        ticket.setPolicyVersion(policyVersion);
        ticket.setIdempotencyKey(idemKey);

        Long ticketId = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            ticket.setTicketNo(newTicketNo());
            try {
                ticketId = afterSaleRepository.insertTicket(ticket);
                break;
            } catch (DuplicateKeyException e) {
                AfterSaleTicketEntity duplicate = afterSaleRepository.findByIdempotencyKey(userId, idemKey);
                if (duplicate != null) {
                    return toVO(duplicate);
                }
                if (attempt == 3) {
                    throw new BizException(ErrorCode.COMMON_ERROR, "售后单提交冲突，请稍后重试");
                }
            }
        }
        if (ticketId == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "售后单创建失败");
        }
        afterSaleRepository.insertItems(ticketId, itemEntities);
        writeLog(ticketId, "CREATE", null, AfterSaleStatus.PENDING_REVIEW.name(),
                "USER", String.valueOf(userId), null);
        return toVO(reload(ticket.getTicketNo()));
    }

    @Override
    @Transactional(readOnly = true)
    public PageResult<AfterSaleTicketVO> listMine(Long userId, String status, String orderNo,
                                                  Integer page, Integer size) {
        return list(userId, status, orderNo, page, size);
    }

    @Override
    @Transactional(readOnly = true)
    public AfterSaleTicketVO detailMine(Long userId, String ticketNo) {
        AfterSaleTicketEntity ticket = afterSaleRepository.findByTicketNoAndUser(ticketNo, userId);
        if (ticket == null) {
            throw new BizException(ErrorCode.AFTER_SALE_NOT_FOUND);
        }
        return toVO(ticket);
    }

    @Override
    @Transactional
    public AfterSaleTicketVO cancelMine(Long userId, String ticketNo) {
        AfterSaleTicketEntity ticket = afterSaleRepository.lockByTicketNoAndUser(ticketNo, userId);
        if (ticket == null) {
            throw new BizException(ErrorCode.AFTER_SALE_NOT_FOUND);
        }
        AfterSaleStatus status = AfterSaleStatus.parse(ticket.getStatus());
        if (status != AfterSaleStatus.PENDING_REVIEW && status != AfterSaleStatus.APPROVED) {
            throw new BizException(ErrorCode.AFTER_SALE_STATUS_INVALID);
        }
        int rows = afterSaleRepository.cancelByUser(ticket.getId(), userId, LocalDateTime.now());
        if (rows != 1) {
            throw new BizException(ErrorCode.AFTER_SALE_STATUS_INVALID);
        }
        writeLog(ticket.getId(), "CANCEL", ticket.getStatus(), AfterSaleStatus.CANCELLED.name(),
                "USER", String.valueOf(userId), null);
        return toVO(reload(ticketNo));
    }

    @Override
    @Transactional
    public AfterSaleTicketVO submitReturnShipment(Long userId, String ticketNo, AfterSaleReturnShipmentDTO dto) {
        if (dto == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "回寄物流信息不能为空");
        }
        String company = limitLength(dto.getReturnCompany(), 64, "退货物流公司");
        String trackingNo = limitLength(dto.getReturnTrackingNo(), 64, "退货物流单号");
        if (company == null || trackingNo == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "请填写退货物流公司和物流单号");
        }
        AfterSaleTicketEntity ticket = afterSaleRepository.lockByTicketNoAndUser(ticketNo, userId);
        if (ticket == null) {
            throw new BizException(ErrorCode.AFTER_SALE_NOT_FOUND);
        }
        if (!AfterSaleType.RETURN_REFUND.name().equals(ticket.getAfterSaleType())
                || !AfterSaleStatus.APPROVED.name().equals(ticket.getStatus())) {
            throw new BizException(ErrorCode.AFTER_SALE_STATUS_INVALID);
        }
        int rows = afterSaleRepository.submitReturnShipment(ticket.getId(), userId, company, trackingNo,
                LocalDateTime.now());
        if (rows != 1) {
            throw new BizException(ErrorCode.AFTER_SALE_STATUS_INVALID);
        }
        writeLog(ticket.getId(), "SUBMIT_RETURN", AfterSaleStatus.APPROVED.name(),
                AfterSaleStatus.RETURNING.name(), "USER", String.valueOf(userId),
                company + " " + trackingNo);
        return toVO(reload(ticketNo));
    }

    @Override
    @Transactional(readOnly = true)
    public PageResult<AfterSaleTicketVO> adminList(String status, String orderNo, Integer page, Integer size) {
        return list(null, status, orderNo, page, size);
    }

    @Override
    @Transactional(readOnly = true)
    public AfterSaleTicketVO adminDetail(String ticketNo) {
        AfterSaleTicketEntity ticket = afterSaleRepository.findByTicketNo(ticketNo);
        if (ticket == null) {
            throw new BizException(ErrorCode.AFTER_SALE_NOT_FOUND);
        }
        return toVO(ticket);
    }

    @Override
    @Transactional
    public AfterSaleTicketVO approve(String ticketNo, AfterSaleReviewDTO dto, Long operatorId) {
        AfterSaleTicketEntity ticket = afterSaleRepository.lockByTicketNo(ticketNo);
        if (ticket == null) {
            throw new BizException(ErrorCode.AFTER_SALE_NOT_FOUND);
        }
        if (!AfterSaleStatus.PENDING_REVIEW.name().equals(ticket.getStatus())) {
            throw new BizException(ErrorCode.AFTER_SALE_STATUS_INVALID);
        }
        String remark = dto == null ? null : limitLength(dto.getRemark(), 500, "审核备注");
        LocalDateTime now = LocalDateTime.now();
        AfterSaleType type = AfterSaleType.parse(ticket.getAfterSaleType());

        if (type == AfterSaleType.REFUND_ONLY) {
            OrdersEntity preview = ordersRepository.getOrderById(ticket.getOrderNo());
            if (preview == null || !Long.valueOf(ticket.getUserId()).equals(preview.getUserId())) {
                throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在或无权查看");
            }
            boolean seckill = Integer.valueOf(OrdersRepository.ORDER_TYPE_SECKILL)
                    .equals(preview.getOrderType());
            if (seckill) {
                // 秒杀退款：先锁活动再锁订单（与统一释放/活动结束任务锁顺序一致），
                // 退款库存回商品库存、资格 status=4 不恢复、写 REFUND_RETURN 台账与 Outbox
                seckillRefundService.refundPaidOrderForAfterSale(
                        ticket.getOrderNo(), ticket.getUserId(), ticket.getTicketNo(), remark);
            } else {
                OrdersEntity order = ordersRepository.lockOrder(ticket.getOrderNo(), ticket.getUserId());
                if (order == null) {
                    throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在或无权查看");
                }
                String orderStatus = order.getStatus();
                boolean unreceived = OrdersRepository.STATUS_PENDING_SHIP.equals(orderStatus)
                        || OrdersRepository.STATUS_SHIPPED.equals(orderStatus);
                if (!unreceived && !OrdersRepository.STATUS_DONE.equals(orderStatus)) {
                    throw new BizException(ErrorCode.ORDER_STATUS_INVALID, "订单当前状态不允许完成退款");
                }
                // 待发货/待收货：按取消订单同一套领域副作用收尾（回补库存/销量/优惠券、订单已取消）
                if (unreceived) {
                    ordersRepository.completeUnreceivedAfterSaleRefund(ticket.getOrderNo(), ticket.getUserId());
                }
            }
            int rows = afterSaleRepository.completeRefundOnly(ticket.getId(), remark,
                    ticket.getApplyAmount(), now);
            if (rows != 1) {
                throw new BizException(ErrorCode.AFTER_SALE_STATUS_INVALID);
            }
            writeLog(ticket.getId(), "APPROVE_REFUND", AfterSaleStatus.PENDING_REVIEW.name(),
                    AfterSaleStatus.COMPLETED.name(), "ADMIN", String.valueOf(operatorId), remark);
        } else if (type == AfterSaleType.RETURN_REFUND) {
            OrdersEntity order = ordersRepository.lockOrder(ticket.getOrderNo(), ticket.getUserId());
            if (order == null) {
                throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在或无权查看");
            }
            if (Integer.valueOf(OrdersRepository.ORDER_TYPE_SECKILL).equals(order.getOrderType())) {
                throw new BizException(ErrorCode.AFTER_SALE_NOT_ALLOWED, "秒杀订单仅支持仅退款");
            }
            if (!OrdersRepository.STATUS_DONE.equals(order.getStatus())) {
                throw new BizException(ErrorCode.ORDER_STATUS_INVALID, "订单当前状态不允许退货退款");
            }
            int rows = afterSaleRepository.approveReturnRefund(ticket.getId(), remark, now);
            if (rows != 1) {
                throw new BizException(ErrorCode.AFTER_SALE_STATUS_INVALID);
            }
            writeLog(ticket.getId(), "APPROVE", AfterSaleStatus.PENDING_REVIEW.name(),
                    AfterSaleStatus.APPROVED.name(), "ADMIN", String.valueOf(operatorId), remark);
        } else {
            throw new BizException(ErrorCode.COMMON_ERROR, "售后类型不合法");
        }
        return toVO(reload(ticketNo));
    }

    @Override
    @Transactional
    public AfterSaleTicketVO reject(String ticketNo, AfterSaleReviewDTO dto, Long operatorId) {
        AfterSaleTicketEntity ticket = afterSaleRepository.lockByTicketNo(ticketNo);
        if (ticket == null) {
            throw new BizException(ErrorCode.AFTER_SALE_NOT_FOUND);
        }
        if (!AfterSaleStatus.PENDING_REVIEW.name().equals(ticket.getStatus())) {
            throw new BizException(ErrorCode.AFTER_SALE_STATUS_INVALID);
        }
        String remark = dto == null ? null : limitLength(dto.getRemark(), 500, "审核备注");
        int rows = afterSaleRepository.reject(ticket.getId(), remark, LocalDateTime.now());
        if (rows != 1) {
            throw new BizException(ErrorCode.AFTER_SALE_STATUS_INVALID);
        }
        writeLog(ticket.getId(), "REJECT", AfterSaleStatus.PENDING_REVIEW.name(),
                AfterSaleStatus.REJECTED.name(), "ADMIN", String.valueOf(operatorId), remark);
        return toVO(reload(ticketNo));
    }

    @Override
    @Transactional
    public AfterSaleTicketVO confirmReturn(String ticketNo, AfterSaleReviewDTO dto, Long operatorId) {
        AfterSaleTicketEntity ticket = afterSaleRepository.lockByTicketNo(ticketNo);
        if (ticket == null) {
            throw new BizException(ErrorCode.AFTER_SALE_NOT_FOUND);
        }
        if (!AfterSaleType.RETURN_REFUND.name().equals(ticket.getAfterSaleType())
                || !AfterSaleStatus.RETURNING.name().equals(ticket.getStatus())) {
            throw new BizException(ErrorCode.AFTER_SALE_STATUS_INVALID);
        }
        String remark = dto == null ? null : limitLength(dto.getRemark(), 500, "审核备注");
        OrdersEntity order = ordersRepository.lockOrder(ticket.getOrderNo(), ticket.getUserId());
        if (order == null) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在或无权查看");
        }
        if (Integer.valueOf(OrdersRepository.ORDER_TYPE_SECKILL).equals(order.getOrderType())) {
            throw new BizException(ErrorCode.AFTER_SALE_NOT_ALLOWED, "秒杀订单仅支持仅退款");
        }
        List<AfterSaleItemEntity> items = afterSaleRepository.getItemsByTicketId(ticket.getId());
        for (AfterSaleItemEntity item : items) {
            if (Boolean.TRUE.equals(order.getStockDeducted())) {
                int rows = afterSaleRepository.addStock(item.getProductId(), item.getQuantity());
                if (rows != 1) {
                    log.warn("售后退货回补库存失败 ticketNo={} productId={}", ticketNo, item.getProductId());
                }
            }
            if (Boolean.TRUE.equals(order.getSalesCounted())) {
                int rows = afterSaleRepository.decreaseSales(item.getProductId(), item.getQuantity());
                if (rows != 1) {
                    log.warn("售后退货回退销量失败 ticketNo={} productId={}", ticketNo, item.getProductId());
                }
            }
        }
        int rows = afterSaleRepository.confirmReturnCompleted(ticket.getId(), remark,
                ticket.getApplyAmount(), LocalDateTime.now());
        if (rows != 1) {
            throw new BizException(ErrorCode.AFTER_SALE_STATUS_INVALID);
        }
        writeLog(ticket.getId(), "CONFIRM_RETURN", AfterSaleStatus.RETURNING.name(),
                AfterSaleStatus.COMPLETED.name(), "ADMIN", String.valueOf(operatorId), remark);
        return toVO(reload(ticketNo));
    }

    private PageResult<AfterSaleTicketVO> list(Long userId, String status, String orderNo,
                                               Integer page, Integer size) {
        int safePage = (page == null || page < 1) ? 1 : page;
        int safeSize = (size == null || size < 1) ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE);
        String safeStatus = normalizeFilterStatus(status);
        String safeOrderNo = trimToNull(orderNo);
        long total = afterSaleRepository.countTickets(userId, safeStatus, safeOrderNo);
        long offset = (long) (safePage - 1) * safeSize;
        List<AfterSaleTicketEntity> tickets = (total == 0 || offset >= Integer.MAX_VALUE)
                ? List.of()
                : afterSaleRepository.listTickets(userId, safeStatus, safeOrderNo, (int) offset, safeSize);
        List<Long> ids = tickets.stream().map(AfterSaleTicketEntity::getId).toList();
        Map<Long, List<AfterSaleItemEntity>> itemMap = afterSaleRepository.getItemsByTicketIds(ids);
        List<AfterSaleTicketVO> rows = tickets.stream()
                .map(t -> toVO(t, itemMap.getOrDefault(t.getId(), List.of())))
                .toList();
        return PageResult.of(rows, total, safePage, safeSize);
    }

    private AfterSaleTicketEntity reload(String ticketNo) {
        AfterSaleTicketEntity ticket = afterSaleRepository.findByTicketNo(ticketNo);
        if (ticket == null) {
            throw new BizException(ErrorCode.AFTER_SALE_NOT_FOUND);
        }
        return ticket;
    }

    private AfterSaleTicketVO toVO(AfterSaleTicketEntity ticket) {
        return toVO(ticket, afterSaleRepository.getItemsByTicketId(ticket.getId()));
    }

    private AfterSaleTicketVO toVO(AfterSaleTicketEntity ticket, List<AfterSaleItemEntity> itemEntities) {
        AfterSaleTicketVO vo = new AfterSaleTicketVO();
        vo.setTicketNo(ticket.getTicketNo());
        vo.setOrderNo(ticket.getOrderNo());
        vo.setAfterSaleType(ticket.getAfterSaleType());
        vo.setStatus(ticket.getStatus());
        vo.setReasonCode(ticket.getReasonCode());
        vo.setReasonText(ticket.getReasonText());
        vo.setSelfReportedFacts(parseFacts(ticket.getSelfReportedFacts()));
        vo.setApplyAmount(ticket.getApplyAmount());
        vo.setRefundAmount(ticket.getRefundAmount());
        vo.setPolicyVersion(ticket.getPolicyVersion());
        vo.setReturnCompany(ticket.getReturnCompany());
        vo.setReturnTrackingNo(ticket.getReturnTrackingNo());
        vo.setReturnedAt(ticket.getReturnedAt());
        vo.setReviewRemark(ticket.getReviewRemark());
        vo.setCreatedAt(ticket.getCreatedAt());
        vo.setUpdatedAt(ticket.getUpdatedAt());
        vo.setReviewedAt(ticket.getReviewedAt());
        vo.setRefundedAt(ticket.getRefundedAt());
        vo.setClosedAt(ticket.getClosedAt());
        List<AfterSaleItemVO> items = new ArrayList<>();
        for (AfterSaleItemEntity e : itemEntities) {
            AfterSaleItemVO iv = new AfterSaleItemVO();
            iv.setOrderItemId(e.getOrderItemId());
            iv.setProductId(e.getProductId());
            iv.setProductName(e.getProductName());
            iv.setSpec(e.getSpec());
            iv.setPrice(e.getPrice());
            iv.setQuantity(e.getQuantity());
            iv.setRefundAmount(e.getRefundAmount());
            items.add(iv);
        }
        vo.setItems(items);
        return vo;
    }

    private void writeLog(long ticketId, String action, String fromStatus, String toStatus,
                          String operatorType, String operatorId, String remark) {
        AfterSaleLogEntity entity = new AfterSaleLogEntity();
        entity.setTicketId(ticketId);
        entity.setAction(action);
        entity.setFromStatus(fromStatus);
        entity.setToStatus(toStatus);
        entity.setOperatorType(operatorType);
        entity.setOperatorId(operatorId);
        entity.setRemark(remark);
        entity.setTraceId(MDC.get(TraceContext.MDC_KEY));
        afterSaleRepository.insertLog(entity);
    }

    private BigDecimal lineGross(OrdersItemsEntity item) {
        BigDecimal price = item.getPrice() == null ? BigDecimal.ZERO : item.getPrice();
        int qty = item.getQuantity() == null ? 0 : item.getQuantity();
        return price.multiply(BigDecimal.valueOf(qty)).setScale(2, RoundingMode.HALF_DOWN);
    }

    /**
     * 按权重把 total 分摊到各行；最后一行吸收分位差，保证合计严格等于 total。
     */
    private List<BigDecimal> allocate(BigDecimal total, List<BigDecimal> weights) {
        List<BigDecimal> out = new ArrayList<>();
        BigDecimal sumWeight = weights.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        if (total == null) {
            total = BigDecimal.ZERO;
        }
        total = total.setScale(2, RoundingMode.HALF_DOWN);
        if (weights.isEmpty()) {
            return out;
        }
        if (sumWeight.signum() <= 0) {
            for (int i = 0; i < weights.size(); i++) {
                out.add(BigDecimal.ZERO.setScale(2, RoundingMode.HALF_DOWN));
            }
            return out;
        }
        BigDecimal allocated = BigDecimal.ZERO;
        for (int i = 0; i < weights.size(); i++) {
            BigDecimal share;
            if (i == weights.size() - 1) {
                share = total.subtract(allocated).setScale(2, RoundingMode.HALF_DOWN);
            } else {
                share = total.multiply(weights.get(i))
                        .divide(sumWeight, 2, RoundingMode.HALF_DOWN);
                allocated = allocated.add(share);
            }
            out.add(share);
        }
        return out;
    }

    private String newTicketNo() {
        return "AS" + LocalDateTime.now().format(TICKET_NO_TIME)
                + String.format("%03d", ThreadLocalRandom.current().nextInt(1000));
    }

    private String normalizeFilterStatus(String status) {
        String s = trimToNull(status);
        if (s == null || "all".equalsIgnoreCase(s) || "全部".equals(s)) {
            return null;
        }
        AfterSaleStatus parsed = AfterSaleStatus.parse(s);
        if (parsed == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "售后状态参数不合法");
        }
        return parsed.name();
    }

    private String normalizeIdempotencyKey(String raw) {
        String key = trimToNull(raw);
        if (key == null) {
            return null;
        }
        if (key.length() > 64) {
            throw new BizException(ErrorCode.COMMON_ERROR, "Idempotency-Key 过长");
        }
        return key;
    }

    private String serializeFacts(Map<String, Object> facts) {
        if (facts == null || facts.isEmpty()) {
            return "{}";
        }
        Object description = facts.get("description");
        if (description instanceof String s && s.length() > 500) {
            throw new BizException(ErrorCode.COMMON_ERROR, "用户自述补充说明最多 500 字");
        }
        String json = objectMapper.writeValueAsString(facts);
        if (json.length() > MAX_FACTS_JSON_LENGTH) {
            throw new BizException(ErrorCode.COMMON_ERROR, "用户自述事实内容过长");
        }
        return json;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseFacts(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            Object value = objectMapper.readValue(json, Object.class);
            return value instanceof Map<?, ?> ? (Map<String, Object>) value : null;
        } catch (Exception e) {
            log.warn("解析用户自述事实失败：{}", e.getMessage());
            return null;
        }
    }

    private String limitLength(String value, int max, String label) {
        String s = trimToNull(value);
        if (s == null) {
            return null;
        }
        if (s.length() > max) {
            throw new BizException(ErrorCode.COMMON_ERROR, label + "最多 " + max + " 字");
        }
        return s;
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String s = value.trim();
        return s.isEmpty() ? null : s;
    }
}
