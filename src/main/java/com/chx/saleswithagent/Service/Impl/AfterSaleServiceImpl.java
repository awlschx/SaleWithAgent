package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Common.TraceContext;
import com.chx.saleswithagent.Constant.AfterSaleStatus;
import com.chx.saleswithagent.Constant.AfterSaleType;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.AfterSaleApplyDTO;
import com.chx.saleswithagent.DTO.AfterSaleItemDTO;
import com.chx.saleswithagent.DTO.AfterSalePrecheckDTO;
import com.chx.saleswithagent.DTO.AfterSalePrecheckItemDTO;
import com.chx.saleswithagent.DTO.AfterSaleReturnShipmentDTO;
import com.chx.saleswithagent.DTO.AfterSaleReviewDTO;
import com.chx.saleswithagent.Entity.AfterSaleItemEntity;
import com.chx.saleswithagent.Entity.AfterSaleLogEntity;
import com.chx.saleswithagent.Entity.AfterSaleTicketEntity;
import com.chx.saleswithagent.Entity.OrdersEntity;
import com.chx.saleswithagent.Entity.OrdersItemsEntity;
import com.chx.saleswithagent.Outbox.ProfileEventPublisher;
import com.chx.saleswithagent.Repository.AfterSaleRepository;
import com.chx.saleswithagent.Repository.OrdersRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Service.AfterSaleRuleMetadataService;
import com.chx.saleswithagent.Service.AfterSaleService;
import com.chx.saleswithagent.Service.SeckillRefundService;
import com.chx.saleswithagent.VO.AfterSaleItemVO;
import com.chx.saleswithagent.VO.AfterSalePrecheckItemVO;
import com.chx.saleswithagent.VO.AfterSalePrecheckVO;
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
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
    private AfterSaleRuleMetadataService ruleMetadataService;
    @Resource
    private ObjectMapper objectMapper;
    @Resource
    private ProfileEventPublisher profileEventPublisher;

    @Value("${app.after-sale.policy-version:2026-12-21.2}")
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
        String afterSaleTypeName = normalizeAfterSaleTypeName(dto.getAfterSaleType());
        AfterSaleType type = AfterSaleType.parse(afterSaleTypeName);
        if (type == null && !"EXCHANGE".equals(afterSaleTypeName)) {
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

        // 订单级资格统一由 Java 规则元数据引擎判定（与 /internal/aftersales/precheck 共用），
        // 不再在 apply 里维护第二套手写状态/类型/秒杀/进行中售后规则。
        boolean afterSaleActive = afterSaleRepository.countActiveByOrderNo(orderNo) > 0;
        AfterSaleRuleMetadataService.Decision policyDecision = ruleMetadataService.evaluate(
                buildRuleFacts(order, afterSaleTypeName, afterSaleActive));
        if (!"eligible".equals(policyDecision.decision())) {
            ErrorCode errorCode = "AFTER_SALE_DUPLICATED".equals(policyDecision.errorCode())
                    ? ErrorCode.AFTER_SALE_DUPLICATED : ErrorCode.AFTER_SALE_NOT_ALLOWED;
            throw new BizException(errorCode, policyDecision.message());
        }

        // 商品行/数量/金额与 precheck 共用同一评估逻辑，避免预检和提交口径漂移
        ItemEvaluation itemEvaluation = evaluateItems(order, dto.getItems());
        if (!itemEvaluation.passed) {
            if (itemEvaluation.errorMessage != null) {
                throw new BizException(itemEvaluation.errorCode, itemEvaluation.errorMessage);
            }
            throw new BizException(itemEvaluation.errorCode);
        }
        BigDecimal applyAmount = itemEvaluation.applyAmount;
        List<AfterSaleItemEntity> itemEntities = itemEvaluation.itemEntities;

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
        AfterSaleTicketVO created = toVO(reload(ticket.getTicketNo()));
        profileEventPublisher.afterSaleApplied(userId, created.getAfterSaleType());
        return created;
    }

    /**
     * 只读预检支撑（供 Python Agent）：不写库、不锁单，返回订单事实 + 商品行/数量/金额试算。
     * 商品行校验与 apply 共用 evaluateItems，避免“预检说可退、提交被拒”的口径漂移。
     */
    @Override
    @Transactional(readOnly = true)
    public AfterSalePrecheckVO precheck(Long userId, AfterSalePrecheckDTO dto) {
        if (dto == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "售后预检参数不能为空");
        }
        String orderNo = trimToNull(dto.getOrderNo());
        if (orderNo == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "缺少订单号");
        }
        String afterSaleTypeName = normalizeAfterSaleTypeName(dto.getAfterSaleType());
        AfterSaleType type = AfterSaleType.parse(afterSaleTypeName);
        if (type == null && !"EXCHANGE".equals(afterSaleTypeName)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "售后类型不合法");
        }
        OrdersEntity order = ordersRepository.getOrderById(orderNo);
        if (order == null || !Long.valueOf(userId).equals(order.getUserId())) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在或无权查看");
        }

        boolean seckill = Integer.valueOf(OrdersRepository.ORDER_TYPE_SECKILL).equals(order.getOrderType());
        boolean afterSaleActive = afterSaleRepository.countActiveByOrderNo(orderNo) > 0;
        AfterSaleRuleMetadataService.Decision orderPolicyDecision = ruleMetadataService.evaluate(
                buildRuleFacts(order, afterSaleTypeName, afterSaleActive));
        boolean fullOrderRequired = seckill || !OrdersRepository.STATUS_DONE.equals(order.getStatus());

        Map<Long, OrdersItemsEntity> orderItems = new LinkedHashMap<>();
        for (OrdersItemsEntity item : ordersRepository.getOrdersItems(List.of(order.getId()))
                .getOrDefault(order.getId(), List.of())) {
            if (item.getOrderItemId() != null) {
                orderItems.put(item.getOrderItemId(), item);
            }
        }

        boolean requestedByCaller = dto.getItems() != null && !dto.getItems().isEmpty();
        boolean autoFullOrder = !requestedByCaller && fullOrderRequired;
        ErrorCode resolveError = null;
        String resolveMessage = null;
        Map<Long, Integer> resolvedForView = new LinkedHashMap<>();
        List<AfterSaleItemDTO> effectiveItems = null;
        if (requestedByCaller) {
            List<AfterSaleItemDTO> resolved = new ArrayList<>();
            for (AfterSalePrecheckItemDTO in : dto.getItems()) {
                if (in == null || in.getQuantity() == null || in.getQuantity() <= 0) {
                    resolveError = ErrorCode.AFTER_SALE_ITEM_INVALID;
                    break;
                }
                Long orderItemId = in.getOrderItemId();
                if (orderItemId == null && in.getProductId() != null) {
                    List<OrdersItemsEntity> candidates = new ArrayList<>();
                    for (OrdersItemsEntity oi : orderItems.values()) {
                        if (!in.getProductId().equals(oi.getProductId())) {
                            continue;
                        }
                        if (in.getSpec() != null && !in.getSpec().isBlank()) {
                            String wantSpec = in.getSpec().trim();
                            String actualSpec = oi.getSpec() == null ? "" : oi.getSpec().trim();
                            if (!wantSpec.equals(actualSpec)) {
                                continue;
                            }
                        }
                        candidates.add(oi);
                    }
                    if (candidates.size() == 1) {
                        orderItemId = candidates.get(0).getOrderItemId();
                    } else if (candidates.size() > 1) {
                        resolveError = ErrorCode.AFTER_SALE_ITEM_INVALID;
                        resolveMessage = "订单中存在多个同商品规格，请指定订单商品行";
                        break;
                    }
                }
                if (orderItemId == null) {
                    resolveError = ErrorCode.AFTER_SALE_ITEM_INVALID;
                    break;
                }
                AfterSaleItemDTO item = new AfterSaleItemDTO();
                item.setOrderItemId(orderItemId);
                item.setQuantity(in.getQuantity());
                resolved.add(item);
                resolvedForView.putIfAbsent(orderItemId, in.getQuantity());
            }
            effectiveItems = resolved;
        } else if (autoFullOrder) {
            effectiveItems = new ArrayList<>();
            for (OrdersItemsEntity oi : orderItems.values()) {
                AfterSaleItemDTO item = new AfterSaleItemDTO();
                item.setOrderItemId(oi.getOrderItemId());
                item.setQuantity(oi.getQuantity());
                effectiveItems.add(item);
                resolvedForView.put(oi.getOrderItemId(), oi.getQuantity());
            }
        }

        ItemEvaluation evaluation = null;
        if (resolveError == null && effectiveItems != null) {
            evaluation = evaluateItems(order, effectiveItems);
        }
        Boolean itemsValid = null;
        Integer itemErrorCode = null;
        String itemErrorMessage = null;
        BigDecimal applyAmount = null;
        if (resolveError != null) {
            itemsValid = false;
            itemErrorCode = resolveError.getCode();
            itemErrorMessage = resolveMessage != null ? resolveMessage : resolveError.getMessage();
        } else if (evaluation != null) {
            itemsValid = evaluation.passed;
            if (evaluation.passed) {
                applyAmount = evaluation.applyAmount;
            } else {
                itemErrorCode = evaluation.errorCode.getCode();
                itemErrorMessage = evaluation.errorMessage != null
                        ? evaluation.errorMessage : evaluation.errorCode.getMessage();
            }
        }

        Map<Long, Integer> used = evaluation != null
                ? evaluation.usedQuantities
                : afterSaleRepository.getUsedQuantitiesByOrderItem(orderNo);
        Map<Long, Integer> requestedForView = evaluation != null
                ? evaluation.requested : resolvedForView;

        List<AfterSalePrecheckItemVO> itemVOs = new ArrayList<>();
        for (OrdersItemsEntity oi : orderItems.values()) {
            AfterSalePrecheckItemVO iv = new AfterSalePrecheckItemVO();
            iv.setOrderItemId(oi.getOrderItemId());
            iv.setProductId(oi.getProductId());
            iv.setProductName(oi.getProductName());
            iv.setSpec(oi.getSpec());
            iv.setPrice(oi.getPrice());
            iv.setPurchasedQuantity(oi.getQuantity());
            int usedQty = used.getOrDefault(oi.getOrderItemId(), 0);
            iv.setUsedQuantity(usedQty);
            iv.setAvailableQuantity(Math.max(0, oi.getQuantity() - usedQty));
            iv.setRequestedQuantity(requestedForView.get(oi.getOrderItemId()));
            BigDecimal lineRefund = evaluation != null && evaluation.passed
                    ? evaluation.lineRefund.get(oi.getOrderItemId()) : null;
            iv.setRefundAmount(lineRefund);
            itemVOs.add(iv);
        }

        BigDecimal maxRefundAmount = null;
        if (autoFullOrder && evaluation != null && evaluation.passed) {
            maxRefundAmount = evaluation.applyAmount;
        } else if (!requestedByCaller && !fullOrderRequired && !orderItems.isEmpty()) {
            Map<Long, Integer> maxRequested = new LinkedHashMap<>();
            for (OrdersItemsEntity oi : orderItems.values()) {
                int usedQty = used.getOrDefault(oi.getOrderItemId(), 0);
                int available = Math.max(0, oi.getQuantity() - usedQty);
                if (available > 0) {
                    maxRequested.put(oi.getOrderItemId(), available);
                }
            }
            if (!maxRequested.isEmpty()) {
                maxRefundAmount = calculateItems(order, orderItems, maxRequested, false).applyAmount;
            }
        }

        // 订单级结论来自 Java 规则元数据；只有订单级 eligible 时，商品行校验失败才覆盖为 AFTER_SALE_ITEM_INVALID
        String decision = orderPolicyDecision.decision();
        String reasonCode = orderPolicyDecision.reasonCode();
        String matchedRuleId = orderPolicyDecision.matchedRuleId();
        String matchedRuleTitle = orderPolicyDecision.matchedRuleTitle();
        String decisionMessage = orderPolicyDecision.message();
        String orderRuleId = null;
        if ("eligible".equals(decision) && (resolveError != null || (evaluation != null && !evaluation.passed))) {
            decision = "ineligible";
            reasonCode = "AFTER_SALE_ITEM_INVALID";
            matchedRuleId = null;
            matchedRuleTitle = null;
            orderRuleId = orderPolicyDecision.matchedRuleId();
            if (resolveError != null) {
                decisionMessage = resolveMessage != null ? resolveMessage : resolveError.getMessage();
            } else {
                decisionMessage = evaluation.errorMessage != null
                        ? evaluation.errorMessage : evaluation.errorCode.getMessage();
            }
        }

        AfterSalePrecheckVO vo = new AfterSalePrecheckVO();
        vo.setOrderNo(order.getOrderNo());
        vo.setStatus(order.getStatus());
        vo.setOrderType(order.getOrderType());
        vo.setReceiveTime(order.getReceiveTime());
        vo.setPaidAt(order.getPaidAt());
        vo.setAfterSaleActive(afterSaleActive);
        vo.setAfterSaleType(afterSaleTypeName);
        vo.setPolicyVersion(policyVersion);
        vo.setDecision(decision);
        vo.setReasonCode(reasonCode);
        vo.setMatchedRuleId(matchedRuleId);
        vo.setMatchedRuleTitle(matchedRuleTitle);
        vo.setMessage(decisionMessage);
        vo.setOrderRuleId(orderRuleId);
        vo.setDecisionSource("JAVA_RULE_METADATA");
        vo.setFullOrderRequired(fullOrderRequired);
        vo.setItemsProvided(requestedByCaller);
        vo.setFullOrderAutoSelected(autoFullOrder);
        vo.setItemsValid(itemsValid);
        vo.setItemErrorCode(itemErrorCode);
        vo.setItemErrorMessage(itemErrorMessage);
        vo.setApplyAmount(applyAmount);
        vo.setMaxRefundAmount(maxRefundAmount);
        vo.setItems(itemVOs);
        return vo;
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
        AfterSaleTicketVO canceled = toVO(reload(ticketNo));
        profileEventPublisher.afterSaleCanceled(userId, canceled.getAfterSaleType());
        return canceled;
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
        AfterSaleTicketVO returned = toVO(reload(ticketNo));
        profileEventPublisher.afterSaleReturnSubmitted(userId, returned.getAfterSaleType());
        return returned;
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

    private static final class ItemEvaluation {
        boolean passed;
        ErrorCode errorCode;
        String errorMessage;
        Map<Long, Integer> requested = new LinkedHashMap<>();
        Map<Long, Integer> usedQuantities = new LinkedHashMap<>();
        Map<Long, BigDecimal> lineRefund = new LinkedHashMap<>();
        List<AfterSaleItemEntity> itemEntities = new ArrayList<>();
        BigDecimal applyAmount;
    }

    private ItemEvaluation failItem(ItemEvaluation evaluation, ErrorCode errorCode, String message) {
        evaluation.passed = false;
        evaluation.errorCode = errorCode;
        evaluation.errorMessage = message;
        return evaluation;
    }

    /**
     * apply 与 precheck 共用的商品行校验 + 金额试算：不写库、不加锁。
     * 规则与历史 apply 完全一致：待发货/待收货/秒杀订单必须整单；已完成普通订单按累计已占用数量校验。
     */
    private ItemEvaluation evaluateItems(OrdersEntity order, List<AfterSaleItemDTO> items) {
        ItemEvaluation evaluation = new ItemEvaluation();
        Map<Long, OrdersItemsEntity> orderItems = new LinkedHashMap<>();
        for (OrdersItemsEntity item : ordersRepository.getOrdersItems(List.of(order.getId()))
                .getOrDefault(order.getId(), List.of())) {
            if (item.getOrderItemId() != null) {
                orderItems.put(item.getOrderItemId(), item);
            }
        }
        evaluation.usedQuantities = new LinkedHashMap<>(
                afterSaleRepository.getUsedQuantitiesByOrderItem(order.getOrderNo()));
        if (orderItems.isEmpty()) {
            return failItem(evaluation, ErrorCode.AFTER_SALE_ITEM_INVALID, "订单商品明细为空，无法申请售后");
        }
        if (items == null || items.isEmpty()) {
            return failItem(evaluation, ErrorCode.AFTER_SALE_ITEM_INVALID, "请选择售后商品");
        }
        for (AfterSaleItemDTO item : items) {
            if (item == null || item.getOrderItemId() == null
                    || item.getQuantity() == null || item.getQuantity() <= 0) {
                return failItem(evaluation, ErrorCode.AFTER_SALE_ITEM_INVALID, null);
            }
            if (!orderItems.containsKey(item.getOrderItemId())) {
                return failItem(evaluation, ErrorCode.AFTER_SALE_ITEM_INVALID, null);
            }
            if (evaluation.requested.put(item.getOrderItemId(), item.getQuantity()) != null) {
                return failItem(evaluation, ErrorCode.AFTER_SALE_ITEM_INVALID, "售后商品不能重复");
            }
        }

        // 秒杀已签收订单也只支持整单仅退款；普通订单已完成允许部分/退货退款
        boolean seckill = Integer.valueOf(OrdersRepository.ORDER_TYPE_SECKILL).equals(order.getOrderType());
        boolean fullOrder = seckill || !OrdersRepository.STATUS_DONE.equals(order.getStatus());
        if (fullOrder) {
            if (evaluation.requested.size() != orderItems.size()) {
                return failItem(evaluation, ErrorCode.AFTER_SALE_ITEM_INVALID,
                        "未发货/待收货订单仅支持整单申请仅退款");
            }
            for (OrdersItemsEntity oi : orderItems.values()) {
                Integer q = evaluation.requested.get(oi.getOrderItemId());
                if (q == null || !q.equals(oi.getQuantity())) {
                    return failItem(evaluation, ErrorCode.AFTER_SALE_ITEM_INVALID,
                            "未发货/待收货订单仅支持整单申请仅退款");
                }
            }
        } else {
            for (Map.Entry<Long, Integer> entry : evaluation.requested.entrySet()) {
                OrdersItemsEntity oi = orderItems.get(entry.getKey());
                int usedQty = evaluation.usedQuantities.getOrDefault(entry.getKey(), 0);
                if (usedQty + entry.getValue() > oi.getQuantity()) {
                    return failItem(evaluation, ErrorCode.AFTER_SALE_ITEM_INVALID, "售后数量超过可申请数量");
                }
            }
        }
        ItemEvaluation priced = calculateItems(order, orderItems, evaluation.requested, fullOrder);
        evaluation.lineRefund = priced.lineRefund;
        evaluation.applyAmount = priced.applyAmount;
        evaluation.itemEntities = priced.itemEntities;
        evaluation.passed = true;
        return evaluation;
    }

    /**
     * 按已校验的 requested 选择计算各行退款金额与合计（fullOrder=true 时将 payAmount 按行权重分摊）。
     */
    private ItemEvaluation calculateItems(OrdersEntity order, Map<Long, OrdersItemsEntity> orderItems,
                                          Map<Long, Integer> requested, boolean fullOrder) {
        ItemEvaluation result = new ItemEvaluation();
        result.requested = requested;
        List<OrdersItemsEntity> allLines = new ArrayList<>(orderItems.values());
        List<BigDecimal> weights = allLines.stream().map(this::lineGross).toList();
        if (fullOrder) {
            BigDecimal payAmount = order.getPayAmount() == null ? BigDecimal.ZERO : order.getPayAmount();
            List<BigDecimal> shares = allocate(payAmount, weights);
            for (int i = 0; i < allLines.size(); i++) {
                result.lineRefund.put(allLines.get(i).getOrderItemId(), shares.get(i));
            }
            result.applyAmount = payAmount.setScale(2, RoundingMode.HALF_DOWN);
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
                result.lineRefund.put(oi.getOrderItemId(), refund);
                sum = sum.add(refund);
            }
            result.applyAmount = sum.setScale(2, RoundingMode.HALF_DOWN);
        }
        List<AfterSaleItemEntity> itemEntities = new ArrayList<>();
        for (Map.Entry<Long, Integer> entry : requested.entrySet()) {
            OrdersItemsEntity oi = orderItems.get(entry.getKey());
            if (oi == null) {
                continue;
            }
            AfterSaleItemEntity item = new AfterSaleItemEntity();
            item.setOrderItemId(oi.getOrderItemId());
            item.setProductId(oi.getProductId());
            item.setProductName(oi.getProductName());
            item.setSpec(oi.getSpec());
            item.setPrice(oi.getPrice());
            item.setQuantity(entry.getValue());
            item.setRefundAmount(result.lineRefund.getOrDefault(entry.getKey(), BigDecimal.ZERO));
            itemEntities.add(item);
        }
        result.itemEntities = itemEntities;
        return result;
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

    private String normalizeAfterSaleTypeName(String raw) {
        String s = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (s.isEmpty()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "售后类型不合法");
        }
        return s;
    }

    /**
     * 组装 Java 规则元数据引擎事实；键名与 Python after_sale_policy.yaml 的事实路径一致。
     * hours_since_receive 为 null 时由元数据三值逻辑处理（缺签收时间由 AS-302 明确拦截）。
     */
    private Map<String, Object> buildRuleFacts(OrdersEntity order, String afterSaleTypeName, boolean afterSaleActive) {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("order.status", order.getStatus());
        facts.put("order.order_type", order.getOrderType());
        facts.put("order.receive_time", order.getReceiveTime());
        facts.put("order.paid_at", order.getPaidAt());
        facts.put("order.after_sale_active", afterSaleActive);
        Double hoursSinceReceive = null;
        if (order.getReceiveTime() != null) {
            hoursSinceReceive = Duration.between(order.getReceiveTime(), LocalDateTime.now()).toMillis() / 3_600_000.0;
        }
        facts.put("hours_since_receive", hoursSinceReceive);
        facts.put("request.after_sale_type", afterSaleTypeName);
        return facts;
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
