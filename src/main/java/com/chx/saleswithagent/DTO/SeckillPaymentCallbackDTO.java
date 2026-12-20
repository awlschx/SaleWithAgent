package com.chx.saleswithagent.DTO;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 秒杀订单支付结果回调请求体（由支付模块/支付渠道回调入口转交）。
 *
 * 约定：
 * - orderNo + paymentNo 定位并幂等识别一次支付；
 * - result 只接受 SUCCESS / FAILED；
 * - paidAt 为支付渠道确认的支付成功时间，SUCCESS 时必填。
 */
@Data
public class SeckillPaymentCallbackDTO {

    /** 秒杀订单号 */
    private String orderNo;

    /** 支付流水号（支付渠道侧唯一） */
    private String paymentNo;

    /** 支付成功时间；FAILED 时可为空 */
    private LocalDateTime paidAt;

    /** 支付结果：SUCCESS / FAILED */
    private String result;
}
