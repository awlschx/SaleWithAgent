package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Common.TraceContext;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.Entity.OrdersEntity;
import com.chx.saleswithagent.Repository.AddressRepository;
import com.chx.saleswithagent.Repository.OrdersRepository;
import com.chx.saleswithagent.Repository.SeckillRedisRepository;
import com.chx.saleswithagent.Service.SeckillAdmissionService;
import com.chx.saleswithagent.VO.SeckillSubmitVO;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * 秒杀受理服务。
 *
 * 只做：参数/地址归属校验 → 生成资格 id → 调 Lua 原子预扣 → 解释 Lua 返回码。
 * 活动时间窗、冻结、库存、用户槽位都以 Redis state/stock/slot 为准（Lua 内完成）；
 * 活动状态/初始库存的预热由后续管理接口/初始化任务负责，缺 state/stock 时脚本返回 SYSTEM_BUSY（失败关闭）。
 * 真实业务动作（落待支付订单、资格状态变化）由 Kafka 消费者 SeckillOrderServiceImpl 异步完成。
 */
@Service
@Slf4j
public class SeckillAdmissionServiceImpl implements SeckillAdmissionService {

    @Resource
    private SeckillRedisRepository seckillRedisRepository;

    @Resource
    private AddressRepository addressRepository;

    @Resource
    private OrdersRepository ordersRepository;

    @Resource
    private MeterRegistry meterRegistry;

    /** Kafka 模式动态熔断：可选依赖，纯单测 new 实例时保持旧行为 */
    @Resource
    private com.chx.saleswithagent.Service.SeckillCircuitBreaker seckillCircuitBreaker;

    private final boolean admissionEnabled;

    public SeckillAdmissionServiceImpl(@Value("${app.outbox.mode:in-process}") String outboxMode) {
        this.admissionEnabled = "kafka".equalsIgnoreCase(outboxMode);
    }

    @Override
    public boolean isAdmissionEnabled() {
        return admissionEnabled && (seckillCircuitBreaker == null || seckillCircuitBreaker.allowsAdmission());
    }

    @Override
    public SeckillSubmitVO submit(long activityId, long productId, long userId, Long addressId) {
        if (!admissionEnabled) {
            return failed("ADMISSION_DISABLED", "秒杀暂未开放");
        }
        if (seckillCircuitBreaker != null && seckillCircuitBreaker.isOpen()) {
            log.warn("秒杀受理被动态熔断拒绝 activityId={} productId={} userId={} reason={}",
                    activityId, productId, userId, seckillCircuitBreaker.snapshot().reason());
            return failed("SYSTEM_BUSY", "秒杀暂不可用，请稍后再试");
        }
        if (activityId <= 0 || productId <= 0 || userId <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "参数不合法");
        }
        if (addressId == null || addressId <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "请选择收货地址");
        }
        if (addressRepository.getAddressByIdAndUserId(addressId, userId) == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "收货地址不存在");
        }

        String qualificationId = UUID.randomUUID().toString();
        String raw;
        try {
            raw = seckillRedisRepository.accept(
                    activityId, productId, userId, qualificationId, addressId,
                    MDC.get(TraceContext.MDC_KEY));
        } catch (Exception e) {
            log.error("秒杀受理 Lua 执行失败，按系统繁忙返回 activityId={} productId={} userId={}",
                    activityId, productId, userId, e);
            return failed("SYSTEM_BUSY", "系统繁忙");
        }

        if (raw == null || raw.isBlank()) {
            return failed("SYSTEM_BUSY", "系统繁忙");
        }
        String[] parts = raw.split("\\|", 3);
        String code = parts[0];
        SeckillSubmitVO vo = switch (code) {
            case "ACCEPTED" -> {
                log.debug("秒杀受理成功 qualificationId={} activityId={} productId={} userId={}",
                        qualificationId, activityId, productId, userId);
                SeckillSubmitVO accepted = new SeckillSubmitVO();
                accepted.setState(SeckillSubmitVO.STATE_PROCESSING);
                accepted.setMessage("已受理，处理中");
                accepted.setQualificationId(parts.length > 1 ? parts[1] : qualificationId);
                meterRegistry.counter("seckill.submit", "result", "ACCEPTED").increment();
                yield accepted;
            }
            case "EXISTING_SUCCESS" -> {
                String orderNo = parts.length > 1 ? parts[1] : null;
                meterRegistry.counter("seckill.submit", "result", "EXISTING_SUCCESS").increment();
                yield existingSuccess(orderNo);
            }
            case "DUPLICATE_CLICK" -> {
                SeckillSubmitVO duplicate = new SeckillSubmitVO();
                duplicate.setState(SeckillSubmitVO.STATE_DUPLICATE_CLICK);
                duplicate.setMessage("请勿重复点击");
                meterRegistry.counter("seckill.submit", "result", "DUPLICATE_CLICK").increment();
                yield duplicate;
            }
            case "SOLD_OUT" -> failed("SOLD_OUT", "已售罄");
            case "NOT_STARTED" -> failed("NOT_STARTED", "活动未开始");
            case "ENDED" -> failed("ENDED", "活动已结束");
            case "FROZEN" -> failed("FROZEN", "活动已停止");
            case "REFUNDED" -> failed("REFUNDED", "订单已退款，不可再次购买");
            default -> {
                log.warn("秒杀受理 Lua 返回未知码 raw={}", raw);
                yield failed("SYSTEM_BUSY", "系统繁忙");
            }
        };
        vo.setActivityId(activityId);
        vo.setProductId(productId);
        return vo;
    }

    private SeckillSubmitVO existingSuccess(String orderNo) {
        SeckillSubmitVO vo = new SeckillSubmitVO();
        vo.setState(SeckillSubmitVO.STATE_SUCCESS);
        // 这是幂等命中用户已有成功订单，不是本次新抢到；前端不得再提示“抢购成功”
        vo.setExistingOrder(true);
        vo.setMessage("您已抢购过该商品，已有成功订单，请勿重复抢购");
        vo.setOrderNo(orderNo);
        if (orderNo != null) {
            OrdersEntity order = ordersRepository.getOrderById(orderNo);
            if (order != null) {
                vo.setPayExpireAt(order.getPayExpireAt());
                vo.setQualificationId(order.getSeckillQualificationId());
                vo.setOrderStatus(order.getStatus());
            }
        }
        return vo;
    }

    private SeckillSubmitVO failed(String reason, String message) {
        SeckillSubmitVO vo = new SeckillSubmitVO();
        vo.setState(SeckillSubmitVO.STATE_FAILED);
        vo.setReason(reason);
        vo.setMessage(message);
        meterRegistry.counter("seckill.submit", "result", reason == null ? "FAILED" : reason).increment();
        return vo;
    }
}
