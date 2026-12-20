package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.SeckillPaymentCallbackDTO;
import com.chx.saleswithagent.VO.SeckillPaymentCallbackVO;

/**
 * 秒杀订单支付回调服务。
 */
public interface SeckillPaymentService {

    SeckillPaymentCallbackVO handleCallback(SeckillPaymentCallbackDTO callback);
}
