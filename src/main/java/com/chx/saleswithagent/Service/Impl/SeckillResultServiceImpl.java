package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.Entity.OrdersEntity;
import com.chx.saleswithagent.Repository.OrdersRepository;
import com.chx.saleswithagent.Repository.SeckillRedisRepository;
import com.chx.saleswithagent.Repository.SeckillReleaseRepository;
import com.chx.saleswithagent.Service.SeckillResultService;
import com.chx.saleswithagent.VO.SeckillSubmitVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 秒杀资格结果查询实现。
 *
 * 状态来源优先级：
 * 1. DB 资格行（0处理中/1已成单/2失败/3已释放/4已退款）→ DB 为权威；
 * 2. DB 资格尚未落库时，查 Redis 用户槽位/在途元数据确认该用户确实在途 → PROCESSING；
 * 3. 查不到任何 DB/Redis 证据 → SYSTEM_BUSY（不会泄露其他用户资格信息）。
 * 轮询接口只读，不修改订单/资格/库存。
 */
@Service
@Slf4j
public class SeckillResultServiceImpl implements SeckillResultService {

    private static final int QUALIFICATION_PROCESSING = 0;
    private static final int QUALIFICATION_ORDERED = 1;
    private static final int QUALIFICATION_FAILED = 2;
    private static final int QUALIFICATION_RELEASED = 3;
    private static final int QUALIFICATION_REFUNDED = 4;

    @Resource
    private SeckillReleaseRepository seckillReleaseRepository;

    @Resource
    private SeckillRedisRepository seckillRedisRepository;

    @Resource
    private OrdersRepository ordersRepository;

    @Override
    public SeckillSubmitVO queryResult(long activityId,
                                       long productId,
                                       String qualificationId,
                                       Long userId) {
        if (activityId <= 0 || productId <= 0 || userId == null || userId <= 0
                || qualificationId == null || qualificationId.isBlank()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "参数不合法");
        }
        String qualId = qualificationId.trim();
        if (qualId.length() > 36) {
            throw new BizException(ErrorCode.COMMON_ERROR, "qualificationId 长度不能超过 36");
        }

        SeckillReleaseRepository.QualificationRow qualification =
                seckillReleaseRepository.findQualification(qualId);
        if (qualification != null) {
            if (qualification.activityId() != activityId
                    || qualification.productId() != productId
                    || qualification.userId() != userId) {
                throw new BizException(ErrorCode.ORDER_NOT_FOUND, "秒杀资格不存在或无权查看");
            }
            return fromQualification(qualification, activityId, productId);
        }

        // 资格行缺失但订单已经落库（异常窗口/投影失败）：按已有订单返回成功
        String orderNo = ordersRepository.findOrderNoBySeckillQualificationId(qualId);
        if (orderNo != null) {
            OrdersEntity order = ordersRepository.getOrderById(orderNo);
            if (order == null || order.getUserId() == null || !order.getUserId().equals(userId)) {
                throw new BizException(ErrorCode.ORDER_NOT_FOUND, "秒杀资格不存在或无权查看");
            }
            return success(orderNo, order.getPayExpireAt(), order.getStatus(),
                    qualId, activityId, productId, "已有成功订单");
        }

        // 资格尚未落库：用 Redis 在途状态确认当前用户确实处理中
        try {
            String slot = seckillRedisRepository.getUserSlot(activityId, productId, userId);
            if (slot != null && slot.startsWith("P|") && qualId.equals(slot.substring(2))) {
                return processing(qualId, activityId, productId);
            }
            String inflightUserId = seckillRedisRepository.getInflightUserId(activityId, productId, qualId);
            if (inflightUserId != null && String.valueOf(userId).equals(inflightUserId.trim())) {
                return processing(qualId, activityId, productId);
            }
        } catch (Exception e) {
            log.warn("查询秒杀资格时 Redis 不可用，按处理中返回 qualificationId={} error={}",
                    qualId, e.toString());
            return processing(qualId, activityId, productId);
        }

        return failed("SYSTEM_BUSY", "系统繁忙", qualId, activityId, productId);
    }

    private SeckillSubmitVO fromQualification(SeckillReleaseRepository.QualificationRow qualification,
                                              long activityId,
                                              long productId) {
        String qualId = qualification.qualificationId();
        if (qualification.status() == QUALIFICATION_PROCESSING) {
            return processing(qualId, activityId, productId);
        }
        if (qualification.status() == QUALIFICATION_ORDERED) {
            String orderNo = qualification.orderNo();
            if (orderNo != null) {
                OrdersEntity order = ordersRepository.getOrderById(orderNo);
                if (order != null && order.getUserId() != null
                        && order.getUserId().equals(qualification.userId())) {
                    return success(orderNo, order.getPayExpireAt(), order.getStatus(),
                            qualId, activityId, productId, "已有成功订单");
                }
            }
            return processing(qualId, activityId, productId);
        }
        if (qualification.status() == QUALIFICATION_FAILED) {
            String reason = qualification.reasonCode();
            return failed(reason == null ? "SYSTEM_BUSY" : reason,
                    messageForReason(reason), qualId, activityId, productId);
        }
        if (qualification.status() == QUALIFICATION_RELEASED) {
            String reason = qualification.reasonCode();
            return failed(reason == null ? "SYSTEM_BUSY" : reason,
                    messageForReason(reason), qualId, activityId, productId);
        }
        if (qualification.status() == QUALIFICATION_REFUNDED) {
            return failed("REFUNDED", "订单已退款", qualId, activityId, productId);
        }
        return failed("SYSTEM_BUSY", "系统繁忙", qualId, activityId, productId);
    }

    private String messageForReason(String reason) {
        if (reason == null) {
            return "系统繁忙";
        }
        return switch (reason) {
            case "ACTIVITY_ENDED", "ACTIVITY_END" -> "活动已结束";
            case "PAY_TIMEOUT" -> "订单超时关闭，资格已恢复，可重新抢";
            case "USER_CANCEL" -> "订单已取消，资格已恢复，可重新抢";
            case "SYSTEM_BUSY" -> "系统繁忙";
            default -> "系统繁忙";
        };
    }

    private SeckillSubmitVO processing(String qualId, long activityId, long productId) {
        SeckillSubmitVO vo = new SeckillSubmitVO();
        vo.setState(SeckillSubmitVO.STATE_PROCESSING);
        vo.setMessage("已受理，处理中");
        vo.setQualificationId(qualId);
        vo.setActivityId(activityId);
        vo.setProductId(productId);
        return vo;
    }

    private SeckillSubmitVO success(String orderNo,
                                    java.time.LocalDateTime payExpireAt,
                                    String orderStatus,
                                    String qualId,
                                    long activityId,
                                    long productId,
                                    String message) {
        SeckillSubmitVO vo = new SeckillSubmitVO();
        vo.setState(SeckillSubmitVO.STATE_SUCCESS);
        vo.setMessage(message);
        vo.setQualificationId(qualId);
        vo.setOrderNo(orderNo);
        vo.setPayExpireAt(payExpireAt);
        vo.setOrderStatus(orderStatus);
        // 结果查询是当前资格的订单结果，不是重复提交命中“已有订单”
        vo.setExistingOrder(false);
        vo.setActivityId(activityId);
        vo.setProductId(productId);
        return vo;
    }

    private SeckillSubmitVO failed(String reason,
                                   String message,
                                   String qualId,
                                   long activityId,
                                   long productId) {
        SeckillSubmitVO vo = new SeckillSubmitVO();
        vo.setState(SeckillSubmitVO.STATE_FAILED);
        vo.setReason(reason);
        vo.setMessage(message);
        vo.setQualificationId(qualId);
        vo.setActivityId(activityId);
        vo.setProductId(productId);
        return vo;
    }
}
