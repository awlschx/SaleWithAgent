package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.SeckillPaymentCallbackDTO;
import com.chx.saleswithagent.Entity.OrdersEntity;
import com.chx.saleswithagent.Repository.OrdersRepository;
import com.chx.saleswithagent.Service.SeckillPaymentService;
import com.chx.saleswithagent.VO.SeckillPaymentCallbackVO;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Locale;

/**
 * 秒杀订单支付服务：外部支付回调 + 用户端“确认支付”模拟入账。
 *
 * 只做参数归一/校验，订单锁、状态 CAS、销量计入在 OrdersRepository.confirmSeckillPayment：
 * 复用现有订单状态机和 sales_counted 防重语义，避免支付回调/模拟支付绕过订单一致性逻辑。
 */
@Service
@Slf4j
public class SeckillPaymentServiceImpl implements SeckillPaymentService {

    private static final int ORDER_NO_MAX_LENGTH = 32;
    private static final int PAYMENT_NO_MAX_LENGTH = 64;

    @Resource
    private OrdersRepository ordersRepository;

    @Resource
    private MeterRegistry meterRegistry;

    @Override
    @Transactional
    public SeckillPaymentCallbackVO handleCallback(SeckillPaymentCallbackDTO callback) {
        if (callback == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "支付回调参数不能为空");
        }
        String orderNo = requireText(callback.getOrderNo(), "订单号", ORDER_NO_MAX_LENGTH);
        String paymentNo = requireText(callback.getPaymentNo(), "支付流水号", PAYMENT_NO_MAX_LENGTH);
        String result = requireText(callback.getResult(), "支付结果", 16).toUpperCase(Locale.ROOT);
        if (!"SUCCESS".equals(result) && !"FAILED".equals(result)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "支付结果仅支持 SUCCESS / FAILED");
        }
        if ("SUCCESS".equals(result) && callback.getPaidAt() == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "支付成功时间不能为空");
        }

        log.info("收到秒杀订单支付回调 orderNo={} paymentNo={} result={}", orderNo, paymentNo, result);
        SeckillPaymentCallbackVO callbackResult =
                ordersRepository.confirmSeckillPayment(orderNo, paymentNo, callback.getPaidAt(), result);
        meterRegistry.counter("seckill.payment", "outcome", callbackResult.getOutcome()).increment();
        return callbackResult;
    }

    @Override
    @Transactional
    public SeckillPaymentCallbackVO mockPay(String orderNo, Long userId) {
        if (userId == null || userId <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "未登录");
        }
        String safeOrderNo = requireText(orderNo, "订单号", ORDER_NO_MAX_LENGTH);
        OrdersEntity order = ordersRepository.getOrderById(safeOrderNo);
        if (order == null || order.getUserId() == null || !order.getUserId().equals(userId)) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND, "订单不存在或无权操作");
        }
        if (!Integer.valueOf(OrdersRepository.ORDER_TYPE_SECKILL).equals(order.getOrderType())) {
            throw new BizException(ErrorCode.COMMON_ERROR, "非秒杀订单不支持模拟支付");
        }
        // 已支付：重复点击幂等返回，不重复入账/计销量
        if (order.getPaidAt() != null || order.getPaymentNo() != null) {
            SeckillPaymentCallbackVO vo = new SeckillPaymentCallbackVO();
            vo.setOrderNo(order.getOrderNo());
            vo.setPaymentNo(order.getPaymentNo());
            vo.setOrderStatus(order.getStatus());
            vo.setOutcome(SeckillPaymentCallbackVO.OUTCOME_ALREADY_PAID);
            vo.setAccepted(true);
            vo.setMessage("订单已支付");
            meterRegistry.counter("seckill.payment", "outcome", vo.getOutcome()).increment();
            return vo;
        }

        // 固定支付流水号：同一订单重复点击/重试使用同一流水号，confirmSeckillPayment 按流水号幂等
        String paymentNo = "MOCKPAY-" + safeOrderNo;
        LocalDateTime paidAt = LocalDateTime.now();
        SeckillPaymentCallbackVO result =
                ordersRepository.confirmSeckillPayment(safeOrderNo, paymentNo, paidAt, "SUCCESS");
        if (result.isAccepted()) {
            BigDecimal amount = order.getPayAmount() == null ? BigDecimal.ZERO : order.getPayAmount();
            log.info("模拟支付成功（未接真实支付渠道）：用户 {} 确认支付订单 {}，模拟转账金额 ¥{}，支付流水 {}",
                    userId, safeOrderNo, amount, paymentNo);
        }
        meterRegistry.counter("seckill.payment", "outcome", result.getOutcome()).increment();
        return result;
    }

    private String requireText(String value, String fieldName, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new BizException(ErrorCode.COMMON_ERROR, fieldName + "不能为空");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new BizException(ErrorCode.COMMON_ERROR, fieldName + "长度不能超过 " + maxLength);
        }
        return trimmed;
    }
}
