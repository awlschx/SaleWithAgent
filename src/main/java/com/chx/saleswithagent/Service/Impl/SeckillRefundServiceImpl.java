package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.Entity.OrdersEntity;
import com.chx.saleswithagent.Outbox.OutboxEventTypes;
import com.chx.saleswithagent.Repository.OrdersRepository;
import com.chx.saleswithagent.Repository.SeckillRedisRepository;
import com.chx.saleswithagent.Repository.SeckillReleaseRepository;
import com.chx.saleswithagent.Service.SeckillRefundService;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Objects;

/**
 * 已支付秒杀订单售后退款实现。
 *
 * 锁顺序与统一释放一致：先锁 seckill_activity，再锁订单/资格，避免与活动结束/关单任务形成
 * activity ↔ order 环形等待。本方法由 AfterSaleServiceImpl 在 ticket 已锁定的同一事务内调用。
 * 库存/销量/订单/资格/台账/Outbox 同事务；Redis 槽位 R|orderNo 投影在提交后尽力执行。
 */
@Service
@Slf4j
public class SeckillRefundServiceImpl implements SeckillRefundService {

    private static final int QUALIFICATION_ORDERED = 1;
    private static final int QUALIFICATION_REFUNDED = 4;
    private static final String STATUS_CANCELED = "已取消";

    @Resource
    private OrdersRepository ordersRepository;

    @Resource
    private SeckillReleaseRepository releaseRepository;

    @Resource
    private SeckillRedisRepository seckillRedisRepository;

    @Resource
    private MeterRegistry meterRegistry;

    @Override
    @Transactional
    public void refundPaidOrderForAfterSale(String orderNo,
                                            Long userId,
                                            String afterSaleTicketNo,
                                            String remark) {
        if (orderNo == null || orderNo.isBlank() || userId == null || userId <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "退款参数不合法");
        }
        OrdersEntity preview = ordersRepository.getOrderById(orderNo);
        if (preview == null || !Objects.equals(preview.getUserId(), userId)) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在或无权操作");
        }
        if (!Integer.valueOf(OrdersRepository.ORDER_TYPE_SECKILL).equals(preview.getOrderType())) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID, "非秒杀订单不走该退款路径");
        }
        String qualificationId = preview.getSeckillQualificationId();
        if (qualificationId == null || qualificationId.isBlank()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀订单缺少资格关联，无法退款");
        }
        SeckillReleaseRepository.QualificationRow previewQualification =
                releaseRepository.findQualification(qualificationId);
        if (previewQualification == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀订单资格不存在，无法退款");
        }

        // 与统一释放保持相同的锁顺序：先活动行，再订单/资格
        SeckillReleaseRepository.ActivityRow activity =
                releaseRepository.lockActivity(previewQualification.activityId());
        if (activity == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀活动不存在，无法退款");
        }
        OrdersEntity order = ordersRepository.lockOrder(orderNo, userId);
        if (order == null) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在或无权操作");
        }
        SeckillReleaseRepository.QualificationRow qualification =
                releaseRepository.lockQualification(qualificationId);
        if (qualification == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀订单资格不存在，无法退款");
        }
        if (!Objects.equals(order.getSeckillQualificationId(), qualificationId)
                || qualification.userId() != userId
                || !orderNo.equals(qualification.orderNo())) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID, "秒杀资格与订单不一致，无法退款");
        }

        String idemKey = "REFUND:" + orderNo;
        boolean ledgerExists = releaseRepository.ledgerExists(idemKey);
        if (STATUS_CANCELED.equals(order.getStatus())
                && qualification.status() == QUALIFICATION_REFUNDED
                && ledgerExists) {
            log.info("秒杀订单已退款，售后重复审批按幂等处理 orderNo={} ticketNo={}",
                    orderNo, afterSaleTicketNo);
            return;
        }
        if (ledgerExists) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID, "秒杀订单退款台账已存在，订单状态不一致");
        }
        String currentStatus = order.getStatus();
        if (!OrdersRepository.STATUS_PENDING_SHIP.equals(currentStatus)
                && !OrdersRepository.STATUS_SHIPPED.equals(currentStatus)
                && !OrdersRepository.STATUS_DONE.equals(currentStatus)) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID,
                    "当前状态为「" + currentStatus + "」，不能退款");
        }
        if (qualification.status() != QUALIFICATION_ORDERED) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID, "秒杀资格状态异常，无法退款");
        }
        if (order.getPaidAt() == null) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID, "订单尚未支付，不能退款");
        }

        long productId = qualification.productId();
        int quantity = 1;
        String safeTicketNo = afterSaleTicketNo == null ? "" : afterSaleTicketNo;
        String safeRemark = remark == null ? "" : remark;

        releaseRepository.insertLedger(activity.id(), productId, qualificationId,
                "REFUND_RETURN", quantity, -quantity, idemKey,
                "秒杀售后退款 ticket=" + safeTicketNo + " " + safeRemark);
        requireRow(releaseRepository.addProductStock(productId, quantity),
                "商品不存在，无法退回秒杀退款库存");
        requireRow(releaseRepository.subtractCarveStock(activity.id(), productId, quantity),
                "活动库存台账不一致，无法退回秒杀退款库存");
        if (releaseRepository.decreaseProductSales(productId, quantity) != 1) {
            log.warn("秒杀退款回退销量失败（计数器与订单不一致）orderNo={} productId={}",
                    orderNo, productId);
        }
        requireRow(releaseRepository.markPaidOrderRefunded(order.getId(), currentStatus),
                "秒杀订单状态已变化，无法退款");
        requireRow(releaseRepository.markQualificationRefunded(qualificationId, orderNo),
                "秒杀资格状态已变化，无法退款");
        ordersRepository.appendSeckillOrderEvent(OutboxEventTypes.ORDER_REFUNDED, orderNo);

        afterCommit(() -> {
            try {
                seckillRedisRepository.markRefunded(activity.id(), productId, userId,
                        qualificationId, orderNo);
            } catch (Exception e) {
                log.warn("秒杀退款更新 Redis 槽位投影失败（DB 已退款，等待后续修复）orderNo={}",
                        orderNo, e);
            }
        });
        meterRegistry.counter("seckill.refund", "result", "REFUNDED").increment();
        log.info("秒杀订单售后退款完成 orderNo={} ticketNo={} activityId={} productId={} qualificationId={}",
                orderNo, safeTicketNo, activity.id(), productId, qualificationId);
    }

    private void requireRow(int rows, String message) {
        if (rows != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, message);
        }
    }

    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
