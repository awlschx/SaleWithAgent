package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.SeckillQualifiedEvent;
import com.chx.saleswithagent.Outbox.OutboxEventTypes;
import com.chx.saleswithagent.Repository.OrdersRepository;
import com.chx.saleswithagent.Repository.SeckillRedisRepository;
import com.chx.saleswithagent.Repository.SeckillReleaseRepository;
import com.chx.saleswithagent.Service.SeckillReleaseService;
import com.chx.saleswithagent.VO.OrdersVO;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 秒杀统一释放服务实现。
 *
 * 并发与一致性要点：
 * 1. 所有会决定“回活动池 / 退商品库存”的路径先 FOR UPDATE 锁 seckill_activity 行，
 *    再锁订单/资格，保证活动结束任务与超时/取消/失败释放对同一活动串行化；
 * 2. 回活动池写 RELEASE_POOL（product_delta=0, carve_delta=0），DB 事务提交后通过
 *    afterCommit 调 Redis 脚本 +1 库存并清槽位；Redis 脚本带释放 marker 防重复；
 * 3. 活动已结束（status=2 或已到 end_at）的释放写 RELEASE_PRODUCT（+1/-1），
 *    更新 products.stock 与 carve_stock，提交后清槽位；
 * 4. 如果 afterCommit 执行时发现活动已经结束（结束任务先回收了活动池），
 *    Redis 不 +1，改由 REQUIRES_NEW 事务补一条商品库存纠正台账；
 * 5. 每资格释放都用唯一幂等键 QUAL:&lt;qualId&gt;:RELEASE，释放一次后重复任务不会二次释放。
 */
@Service
@Slf4j
public class SeckillReleaseServiceImpl implements SeckillReleaseService {

    private static final int ACTIVITY_ENDED = 2;
    private static final int QUALIFICATION_ORDERED = 1;
    private static final int QUALIFICATION_FAILED = 2;
    private static final int QUALIFICATION_RELEASED = 3;

    @Resource
    private SeckillReleaseRepository releaseRepository;

    @Resource
    private SeckillRedisRepository seckillRedisRepository;

    @Resource
    private OrdersRepository ordersRepository;

    @Resource
    private MeterRegistry meterRegistry;

    @Override
    @Transactional
    public void releaseQualifiedWithoutOrder(SeckillQualifiedEvent event, String reasonCode) {
        if (event == null || event.getQualificationId() == null || event.getQualificationId().isBlank()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀资格事件不完整，无法释放");
        }
        String qualificationId = event.getQualificationId().trim();
        if (qualificationId.length() > 36) {
            throw new BizException(ErrorCode.COMMON_ERROR, "qualificationId 长度不能超过 36");
        }
        long activityId = requirePositive(event.getActivityId(), "activityId");
        long productId = requirePositive(event.getProductId(), "productId");
        long userId = requirePositive(event.getUserId(), "userId");

        // 幂等：订单已存在说明落单实际成功，不能释放；资格已存在说明之前已处理/释放过
        if (ordersRepository.findOrderNoBySeckillQualificationId(qualificationId) != null) {
            log.info("秒杀资格已有订单，跳过失败释放 qualificationId={}", qualificationId);
            return;
        }
        SeckillReleaseRepository.QualificationRow existing = releaseRepository.findQualification(qualificationId);
        if (existing != null) {
            log.info("秒杀资格已存在，跳过重复失败释放 qualificationId={} status={} reason={}",
                    qualificationId, existing.status(), existing.reasonCode());
            if (existing.status() == QUALIFICATION_FAILED || existing.status() == QUALIFICATION_RELEASED) {
                afterCommit(() -> clearSlotSafely(existing.activityId(), existing.productId(),
                        existing.userId(), qualificationId, ""));
            }
            return;
        }

        SeckillReleaseRepository.ActivityRow activity = releaseRepository.lockActivity(activityId);
        if (activity == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀活动不存在，无法释放库存");
        }
        // 锁活动后再做一次幂等检查，避免与同一资格的其他处理并发
        if (ordersRepository.findOrderNoBySeckillQualificationId(qualificationId) != null
                || releaseRepository.findQualification(qualificationId) != null) {
            log.info("锁活动后发现订单或资格已存在，跳过失败释放 qualificationId={}", qualificationId);
            return;
        }

        boolean ended = isEnded(activity, LocalDateTime.now());
        String idemKey = "QUAL:" + qualificationId + ":RELEASE";
        String remark = "资格失败释放：" + reasonCode;

        releaseRepository.insertFailedQualification(qualificationId, activityId, productId, userId, reasonCode);
        if (ended) {
            releaseRepository.insertLedger(activityId, productId, qualificationId,
                    "RELEASE_PRODUCT", 1, -1, idemKey, remark);
            requireRow(releaseRepository.addProductStock(productId, 1),
                    "商品不存在，无法释放秒杀库存");
            requireRow(releaseRepository.subtractCarveStock(activityId, productId, 1),
                    "活动库存台账不一致，无法释放秒杀库存");
            afterCommit(() -> clearSlotSafely(activityId, productId, userId, qualificationId, ""));
        } else {
            releaseRepository.insertLedger(activityId, productId, qualificationId,
                    "RELEASE_POOL", 0, 0, idemKey, remark);
            schedulePoolReturn(activityId, productId, userId, qualificationId, "");
        }
        meterRegistry.counter("seckill.release",
                "reason", reasonCode, "destination", ended ? "PRODUCT_STOCK" : "ACTIVITY_POOL").increment();
        log.info("秒杀资格失败释放完成 qualificationId={} reason={} destination={}",
                qualificationId, reasonCode, ended ? "PRODUCT_STOCK" : "ACTIVITY_POOL");
    }

    @Override
    @Transactional
    public void closeTimeoutOrder(String orderNo) {
        releasePendingOrder(orderNo, "PAY_TIMEOUT", null);
    }

    @Override
    @Transactional
    public OrdersVO cancelPendingOrder(String orderNo, Long userId) {
        if (userId == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "未登录");
        }
        releasePendingOrder(orderNo, "USER_CANCEL", userId);
        return ordersRepository.getTrueOrdersVO(orderNo);
    }

    /**
     * 活动结束任务：锁活动 → Redis 幂等回收活动池 → DB 退回商品库存 →
     * 逐个关闭待支付订单并退商品库存 → 活动状态置为已结束。
     * 事务失败时 DB 回滚，Redis 结束回收 marker 保留金额，下一轮任务可幂等重试。
     */
    @Override
    @Transactional
    public void endActivity(long activityId) {
        endActivityInternal(activityId, false);
    }

    @Override
    @Transactional
    public void endActivityManually(long activityId) {
        endActivityInternal(activityId, true);
    }

    private void endActivityInternal(long activityId, boolean force) {
        SeckillReleaseRepository.ActivityRow activity = releaseRepository.lockActivity(activityId);
        if (activity == null) {
            return;
        }
        if (activity.status() == ACTIVITY_ENDED) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        // 定时任务必须等活动 end_at；管理员手动提前结束允许跳过该时间判断
        if (!force && activity.endAt() != null && now.isBefore(activity.endAt())) {
            return;
        }

        List<SeckillReleaseRepository.ActivityProductRow> products =
                releaseRepository.findActivityProducts(activityId);
        for (SeckillReleaseRepository.ActivityProductRow product : products) {
            String drained = seckillRedisRepository.drainActivityPool(activityId, product.productId());
            int amount = parseDrainedAmount(drained, activityId, product.productId());
            if (amount <= 0) {
                continue;
            }
            String idemKey = "ACT:" + activityId + ":PROD:" + product.productId() + ":END_RETURN";
            if (releaseRepository.ledgerExists(idemKey)) {
                continue;
            }
            releaseRepository.insertLedger(activityId, product.productId(), null,
                    "ACTIVITY_END_RETURN", amount, -amount, idemKey, "活动结束剩余活动池退回商品库存");
            requireRow(releaseRepository.addProductStock(product.productId(), amount),
                    "商品不存在，无法退回活动结束库存");
            requireRow(releaseRepository.subtractCarveStock(activityId, product.productId(), amount),
                    "活动库存台账不一致，无法退回活动结束库存");
        }

        List<String> pendingOrderNos = releaseRepository.findPendingOrderNosByActivity(activityId);
        for (String orderNo : pendingOrderNos) {
            releasePendingOrderWithLockedActivity(activity, orderNo, "ACTIVITY_END", null);
        }

        requireRow(releaseRepository.markActivityEnded(activityId), "秒杀活动状态已变化，无法结束活动");
        log.info("秒杀活动结束释放完成 activityId={} drainedProducts={} closedOrders={}",
                activityId, products.size(), pendingOrderNos.size());
    }

    /**
     * 待支付订单统一关单；活动锁在方法内先获取，再锁订单和资格。
     */
    private void releasePendingOrder(String orderNo, String reasonCode, Long requiredUserId) {
        if (orderNo == null || orderNo.isBlank()) {
            if (requiredUserId != null) {
                throw new BizException(ErrorCode.ORDER_NOT_FOUND);
            }
            return;
        }
        SeckillReleaseRepository.OrderReleaseRow pre = releaseRepository.findOrderForRelease(orderNo);
        if (pre == null) {
            if (requiredUserId != null) {
                throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在或无权操作");
            }
            return;
        }
        if (requiredUserId != null && !Long.valueOf(pre.userId()).equals(requiredUserId)) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在或无权操作");
        }
        if (!Integer.valueOf(OrdersRepository.ORDER_TYPE_SECKILL).equals(pre.orderType())) {
            if (requiredUserId != null) {
                throw new BizException(ErrorCode.COMMON_ERROR, "非秒杀订单");
            }
            return;
        }
        if (!"待支付".equals(pre.status())) {
            if (requiredUserId != null) {
                throw new BizException(ErrorCode.ORDER_STATUS_INVALID,
                        "当前状态为「" + pre.status() + "」，不能取消");
            }
            return;
        }
        String qualificationId = pre.qualificationId();
        if (qualificationId == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀订单缺少资格关联，无法释放");
        }
        SeckillReleaseRepository.QualificationRow qualification =
                releaseRepository.findQualification(qualificationId);
        if (qualification == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀订单资格不存在，无法释放");
        }
        SeckillReleaseRepository.ActivityRow activity =
                releaseRepository.lockActivity(qualification.activityId());
        if (activity == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀活动不存在，无法释放");
        }
        releasePendingOrderWithLockedActivity(activity, orderNo, reasonCode, requiredUserId);
    }

    /**
     * 已持有活动行锁的前提下关闭待支付订单：重锁订单/资格并复核，写释放台账，
     * 更新订单状态与资格状态，提交后清理 Redis 槽位/库存投影。
     */
    private void releasePendingOrderWithLockedActivity(SeckillReleaseRepository.ActivityRow activity,
                                                       String orderNo,
                                                       String reasonCode,
                                                       Long requiredUserId) {
        SeckillReleaseRepository.OrderReleaseRow order = releaseRepository.lockOrderForRelease(orderNo);
        if (order == null) {
            if (requiredUserId != null) {
                throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在或无权操作");
            }
            return;
        }
        if (requiredUserId != null && !Long.valueOf(order.userId()).equals(requiredUserId)) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在或无权操作");
        }
        if (!Integer.valueOf(OrdersRepository.ORDER_TYPE_SECKILL).equals(order.orderType())) {
            if (requiredUserId != null) {
                throw new BizException(ErrorCode.COMMON_ERROR, "非秒杀订单");
            }
            return;
        }
        if (!"待支付".equals(order.status())) {
            if (requiredUserId != null) {
                throw new BizException(ErrorCode.ORDER_STATUS_INVALID,
                        "当前状态为「" + order.status() + "」，不能取消");
            }
            return;
        }
        String qualificationId = order.qualificationId();
        if (qualificationId == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀订单缺少资格关联，无法释放");
        }
        SeckillReleaseRepository.QualificationRow qualification =
                releaseRepository.lockQualification(qualificationId);
        if (qualification == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀订单资格不存在，无法释放");
        }
        if (qualification.activityId() != activity.id()
                || qualification.status() != QUALIFICATION_ORDERED
                || qualification.userId() != order.userId()
                || !orderNo.equals(qualification.orderNo())) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID,
                    "秒杀资格状态异常，无法释放库存");
        }

        boolean ended = isEnded(activity, LocalDateTime.now());
        String idemKey = "QUAL:" + qualificationId + ":RELEASE";
        if (releaseRepository.ledgerExists(idemKey)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀释放台账已存在，订单/资格状态不一致");
        }
        String remark = "关单释放：" + reasonCode;
        if (ended) {
            releaseRepository.insertLedger(activity.id(), qualification.productId(), qualificationId,
                    "RELEASE_PRODUCT", 1, -1, idemKey, remark);
            requireRow(releaseRepository.addProductStock(qualification.productId(), 1),
                    "商品不存在，无法释放秒杀库存");
            requireRow(releaseRepository.subtractCarveStock(activity.id(), qualification.productId(), 1),
                    "活动库存台账不一致，无法释放秒杀库存");
        } else {
            releaseRepository.insertLedger(activity.id(), qualification.productId(), qualificationId,
                    "RELEASE_POOL", 0, 0, idemKey, remark);
        }

        requireRow(releaseRepository.markOrderCanceled(order.id()), "秒杀订单状态已变化，无法关闭");
        requireRow(releaseRepository.markQualificationReleased(qualificationId, reasonCode),
                "秒杀资格状态已变化，无法释放");
        // 待支付关单同样写 Outbox 取消事件（超时/用户取消/活动结束共用）
        ordersRepository.appendSeckillOrderEvent(OutboxEventTypes.ORDER_CANCELED, orderNo);

        if (ended) {
            afterCommit(() -> clearSlotSafely(activity.id(), qualification.productId(),
                    qualification.userId(), qualificationId, orderNo));
        } else {
            schedulePoolReturn(activity.id(), qualification.productId(),
                    qualification.userId(), qualificationId, orderNo);
        }
        meterRegistry.counter("seckill.release",
                "reason", reasonCode, "destination", ended ? "PRODUCT_STOCK" : "ACTIVITY_POOL").increment();
        log.info("秒杀订单释放完成 reason={} orderNo={} qualificationId={} destination={}",
                reasonCode, orderNo, qualificationId, ended ? "PRODUCT_STOCK" : "ACTIVITY_POOL");
    }

    private boolean isEnded(SeckillReleaseRepository.ActivityRow activity, LocalDateTime now) {
        return activity.status() == ACTIVITY_ENDED
                || (activity.endAt() != null && !now.isBefore(activity.endAt()));
    }

    private int parseDrainedAmount(String drained, long activityId, long productId) {
        if (drained == null) {
            throw new BizException(ErrorCode.COMMON_ERROR,
                    "秒杀活动结束回收库存失败 activityId=" + activityId + " productId=" + productId);
        }
        try {
            int amount = Integer.parseInt(drained);
            if (amount < 0) {
                throw new NumberFormatException("negative");
            }
            return amount;
        } catch (NumberFormatException e) {
            throw new BizException(ErrorCode.COMMON_ERROR,
                    "秒杀活动结束回收库存失败 drainResult=" + drained
                            + " activityId=" + activityId + " productId=" + productId);
        }
    }

    private long requirePositive(Long value, String name) {
        if (value == null || value <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, name + " 必须为正数");
        }
        return value;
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
                    runSafely(action);
                }
            });
        } else {
            runSafely(action);
        }
    }

    private void runSafely(Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            log.warn("秒杀释放 Redis 投影更新失败（DB 台账已提交，等待后续对账修复）", e);
        }
    }

    /**
     * 释放回活动池的 Redis 投影：事务提交后执行。
     * 如果 Redis 判定活动已结束（结束任务已回收活动池），不把库存加回池子，
     * 改为用新事务补一条退回商品库存的纠正台账，保证最终退到正确位置。
     */
    private void schedulePoolReturn(long activityId,
                                    long productId,
                                    long userId,
                                    String qualificationId,
                                    String orderNo) {
        afterCommit(() -> runSafely(() -> {
            String result = seckillRedisRepository.returnToPool(
                    activityId, productId, userId, qualificationId, orderNo);
            if ("ENDED".equals(result)) {
                log.warn("活动已结束，将释放回活动池改为退回商品库存 qualificationId={}", qualificationId);
                releaseRepository.applyReleaseCorrectionToProductStock(
                        activityId, productId, qualificationId);
            } else if (!"OK".equals(result) && !"ALREADY".equals(result)) {
                log.error("秒杀释放回活动池 Redis 返回异常 result={} qualificationId={}",
                        result, qualificationId);
            }
        }));
    }

    private void clearSlotSafely(long activityId,
                                 long productId,
                                 long userId,
                                 String qualificationId,
                                 String orderNo) {
        runSafely(() -> seckillRedisRepository.clearSlot(
                activityId, productId, userId, qualificationId, orderNo));
    }
}
