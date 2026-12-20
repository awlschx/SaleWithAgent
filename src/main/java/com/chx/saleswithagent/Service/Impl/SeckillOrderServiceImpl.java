package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.SeckillQualifiedEvent;
import com.chx.saleswithagent.Entity.AddressEntity;
import com.chx.saleswithagent.Repository.AddressRepository;
import com.chx.saleswithagent.Repository.OrdersRepository;
import com.chx.saleswithagent.Repository.SeckillOrderRepository;
import com.chx.saleswithagent.Repository.SeckillRedisRepository;
import com.chx.saleswithagent.Service.SeckillOrderService;
import com.chx.saleswithagent.VO.AddressVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;

/**
 * 秒杀落单服务。
 *
 * 处理一次资格事件（at-least-once）：
 * 1. 已有订单/资格 → 幂等跳过；
 * 2. 活动已结束（状态=已结束或已到 end_at）→ 资格失败 ACTIVITY_ENDED，
 *    按台账幂等键把该资格 1 件库存退回商品库存（不再落单）；
 * 3. 活动仍进行（冻结只停新提交，在途继续）→ 校验地址与商品，调用
 *    OrdersRepository.createSeckillPendingOrder 创建“待支付”秒杀单（sales_counted=0、
 *    pay_expire_at=落单时间+15 分钟），再写已成单资格。
 *
 * 事务边界：本方法 @Transactional，订单/明细/资格/失败释放同属一个本地事务；
 * 任何异常回滚并抛给 Kafka 错误处理重试，重复投递由唯一索引与上述幂等分支兜底。
 */
@Service
@Slf4j
public class SeckillOrderServiceImpl implements SeckillOrderService {

    private static final int ACTIVITY_ENDED = 2;
    private static final int QUALIFICATION_ORDERED = 1;
    private static final int QUALIFICATION_FAILED = 2;
    private static final int QUALIFICATION_RELEASED = 3;
    private static final int QUALIFICATION_ID_MAX_LENGTH = 36;

    @Resource
    private SeckillOrderRepository seckillOrderRepository;

    @Resource
    private SeckillRedisRepository seckillRedisRepository;

    @Resource
    private OrdersRepository ordersRepository;

    @Resource
    private AddressRepository addressRepository;

    @Resource
    private ObjectMapper objectMapper;

    @Override
    @Transactional
    public void handleQualified(SeckillQualifiedEvent event) {
        String qualificationId = validateAndGetQualificationId(event);

        // 1) 幂等快路径：已有订单直接成功返回（重复/延迟消息不再处理）
        String existingOrderNo = ordersRepository.findOrderNoBySeckillQualificationId(qualificationId);
        if (existingOrderNo != null) {
            log.info("秒杀资格事件重复，已有订单，幂等跳过 qualificationId={} orderNo={}",
                    qualificationId, existingOrderNo);
            // 重复事件可能来自上一次 Redis 槽位投影失败的场景：提交后尽力把 P| 更新为 S|
            afterCommitProjection(() -> seckillRedisRepository.markOrdered(
                    event.getActivityId(), event.getProductId(), event.getUserId(),
                    qualificationId, existingOrderNo));
            return;
        }

        // 2) 已有资格行：成功/失败/释放/退款都是终态，重复事件直接跳过
        SeckillOrderRepository.QualificationSnapshot existingQualification =
                seckillOrderRepository.findQualification(qualificationId);
        if (existingQualification != null) {
            log.info("秒杀资格已存在，跳过重复事件 qualificationId={} status={} reasonCode={} orderNo={}",
                    qualificationId, existingQualification.status(),
                    existingQualification.reasonCode(), existingQualification.orderNo());
            if (existingQualification.status() == QUALIFICATION_ORDERED
                    && existingQualification.orderNo() != null) {
                afterCommitProjection(() -> seckillRedisRepository.markOrdered(
                        existingQualification.activityId(), existingQualification.productId(),
                        existingQualification.userId(), qualificationId,
                        existingQualification.orderNo()));
            } else if (existingQualification.status() == QUALIFICATION_FAILED
                    || existingQualification.status() == QUALIFICATION_RELEASED) {
                afterCommitProjection(() -> seckillRedisRepository.clearProcessingSlot(
                        existingQualification.activityId(), existingQualification.productId(),
                        existingQualification.userId(), qualificationId));
            }
            return;
        }

        SeckillOrderRepository.ActivityProductSnapshot activityProduct =
                seckillOrderRepository.findActivityProduct(event.getActivityId(), event.getProductId());
        if (activityProduct == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀活动商品不存在");
        }

        LocalDateTime now = LocalDateTime.now();
        // 状态已结束或已到结束时间（即使生命周期任务尚未把 status 更新为已结束，时间一到也拒绝落单）
        if (activityProduct.activityStatus() == ACTIVITY_ENDED
                || (activityProduct.endAt() != null && !now.isBefore(activityProduct.endAt()))) {
            seckillOrderRepository.insertFailedQualification(
                    qualificationId, activityProduct.activityId(), activityProduct.productId(),
                    event.getUserId(), "ACTIVITY_ENDED");
            seckillOrderRepository.releaseOneToProductStock(
                    qualificationId, activityProduct.activityId(), activityProduct.productId());
            log.info("秒杀活动已结束，在途资格判失败并退回商品库存 qualificationId={} activityId={} productId={}",
                    qualificationId, activityProduct.activityId(), activityProduct.productId());
            afterCommitProjection(() -> seckillRedisRepository.clearProcessingSlot(
                    activityProduct.activityId(), activityProduct.productId(),
                    event.getUserId(), qualificationId));
            return;
        }

        if (activityProduct.startAt() != null && now.isBefore(activityProduct.startAt())) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀活动尚未开始");
        }

        // 3) 地址：必须属于当前用户，落单时做地址快照（与普通下单口径一致）
        AddressEntity address = addressRepository.getAddressByIdAndUserId(event.getAddressId(), event.getUserId());
        if (address == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "收货地址不存在");
        }
        AddressVO addressVO = new AddressVO();
        BeanUtils.copyProperties(address, addressVO);
        String addressJson = objectMapper.writeValueAsString(addressVO);

        // 4) 商品：名称/规格快照，价格用活动商品的秒杀价
        SeckillOrderRepository.ProductSnapshot product =
                seckillOrderRepository.findProduct(event.getProductId());
        if (product == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "商品不存在或已下架");
        }

        // 5) 先落待支付订单（与普通 addOrders 隔离：不扣 products.stock、不计销量）
        OrdersRepository.SeckillOrderCreation creation = ordersRepository.createSeckillPendingOrder(
                qualificationId, event.getUserId(), event.getProductId(),
                product.name(), product.spec(), activityProduct.seckillPrice(), addressJson);
        if (!creation.created()) {
            // 并发重复事件：另一事务已落单，本事务无写入，直接幂等返回
            log.info("秒杀订单并发幂等命中 qualificationId={} orderNo={}",
                    qualificationId, creation.orderNo());
            afterCommitProjection(() -> seckillRedisRepository.markOrdered(
                    activityProduct.activityId(), activityProduct.productId(),
                    event.getUserId(), qualificationId, creation.orderNo()));
            return;
        }

        // 6) 同一事务写已成单资格，订单与资格一致提交/回滚
        seckillOrderRepository.insertOrderedQualification(
                qualificationId, activityProduct.activityId(), activityProduct.productId(),
                event.getUserId(), creation.orderNo());

        // 7) DB 提交后再更新 Redis 槽位投影（P|qualId -> S|orderNo、清 inflight）；失败只告警不回滚订单
        afterCommitProjection(() -> seckillRedisRepository.markOrdered(
                activityProduct.activityId(), activityProduct.productId(),
                event.getUserId(), qualificationId, creation.orderNo()));

        log.info("秒杀落单成功 qualificationId={} orderNo={} userId={} activityId={} productId={} " +
                        "payExpireAt=落单时间+15分钟",
                qualificationId, creation.orderNo(), event.getUserId(),
                activityProduct.activityId(), activityProduct.productId());
    }

    /**
     * 事务提交后更新 Redis 槽位投影；Redis 失败只告警，不回滚已提交的数据库事实。
     * DB 是权威，槽位投影的差异留给后续对账修复。
     */
    private void afterCommitProjection(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    runProjectionSafely(action);
                }
            });
        } else {
            runProjectionSafely(action);
        }
    }

    private void runProjectionSafely(Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            log.warn("秒杀 Redis 槽位投影更新失败（DB 为权威，等待后续对账修复）", e);
        }
    }

    private String validateAndGetQualificationId(SeckillQualifiedEvent event) {
        if (event == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀资格事件不能为空");
        }
        if (event.getQualificationId() == null || event.getQualificationId().isBlank()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "qualificationId 不能为空");
        }
        String qualificationId = event.getQualificationId().trim();
        if (qualificationId.length() > QUALIFICATION_ID_MAX_LENGTH) {
            throw new BizException(ErrorCode.COMMON_ERROR, "qualificationId 长度不能超过 " + QUALIFICATION_ID_MAX_LENGTH);
        }
        requirePositive(event.getActivityId(), "activityId");
        requirePositive(event.getProductId(), "productId");
        requirePositive(event.getUserId(), "userId");
        requirePositive(event.getAddressId(), "addressId");
        return qualificationId;
    }

    private void requirePositive(Long value, String fieldName) {
        if (value == null || value <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, fieldName + " 必须为正数");
        }
    }
}
