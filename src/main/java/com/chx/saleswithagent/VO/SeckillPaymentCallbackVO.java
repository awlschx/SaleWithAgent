package com.chx.saleswithagent.VO;

import lombok.Data;

/**
 * 秒杀订单支付回调处理结果。
 *
 * 支付渠道拿到 HTTP 200 + 具体 outcome 后即可停止重试；
 * LATE_PAYMENT_REFUND 表示订单已关闭、本次入账被拒绝，由支付侧按失败交易退款。
 */
@Data
public class SeckillPaymentCallbackVO {

    /** 首次入账成功：待支付 → 待发货，已计销量 */
    public static final String OUTCOME_PAID = "PAID";

    /** 重复成功回调：已支付，幂等返回，不重复计销量 */
    public static final String OUTCOME_ALREADY_PAID = "ALREADY_PAID";

    /** 支付失败回调已确认：订单保持待支付，等待超时关单或重试支付 */
    public static final String OUTCOME_PAYMENT_FAILED = "PAYMENT_FAILED_ACK";

    /** 关单后迟到的支付成功回调：拒绝入账，支付侧按失败交易退款 */
    public static final String OUTCOME_LATE_PAYMENT_REFUND = "LATE_PAYMENT_REFUND";

    private String orderNo;
    private String paymentNo;
    /** 处理后的订单状态；LATE_PAYMENT_REFUND 时仍为已取消 */
    private String orderStatus;
    /** 见本类 OUTCOME_* 常量 */
    private String outcome;
    /** 是否被接受入账（LATE_PAYMENT_REFUND 为 false） */
    private boolean accepted;
    private String message;
}
