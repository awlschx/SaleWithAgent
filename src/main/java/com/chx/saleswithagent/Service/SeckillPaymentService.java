package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.SeckillPaymentCallbackDTO;
import com.chx.saleswithagent.VO.SeckillPaymentCallbackVO;

/**
 * 秒杀订单支付回调服务。
 */
public interface SeckillPaymentService {

    SeckillPaymentCallbackVO handleCallback(SeckillPaymentCallbackDTO callback);

    /**
     * 用户端“确认支付”：不接真实支付渠道，点击即视为支付成功并完成入账。
     * 订单归属校验在当前用户；支付流水号固定按订单号生成，保证重复点击幂等。
     */
    SeckillPaymentCallbackVO mockPay(String orderNo, Long userId);
}
