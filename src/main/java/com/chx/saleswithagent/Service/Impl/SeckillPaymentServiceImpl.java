package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.SeckillPaymentCallbackDTO;
import com.chx.saleswithagent.Repository.OrdersRepository;
import com.chx.saleswithagent.Service.SeckillPaymentService;
import com.chx.saleswithagent.VO.SeckillPaymentCallbackVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

/**
 * 秒杀订单支付回调服务。
 *
 * 只做参数归一/校验，订单锁、状态 CAS、销量计入在 OrdersRepository.confirmSeckillPayment：
 * 复用现有订单状态机和 sales_counted 防重语义，避免支付回调绕过订单一致性逻辑。
 */
@Service
@Slf4j
public class SeckillPaymentServiceImpl implements SeckillPaymentService {

    private static final int ORDER_NO_MAX_LENGTH = 32;
    private static final int PAYMENT_NO_MAX_LENGTH = 64;

    @Resource
    private OrdersRepository ordersRepository;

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
        return ordersRepository.confirmSeckillPayment(orderNo, paymentNo, callback.getPaidAt(), result);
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
