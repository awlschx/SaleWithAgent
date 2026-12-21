package com.chx.saleswithagent.Service;

/**
 * 已支付秒杀订单售后退款。
 *
 * 领域副作用：商品库存 +1、活动 carve_stock -1、商品销量回退、订单置已取消且 sales_counted=0、
 * 资格置已退款（status=4，不恢复购买资格）、写 REFUND_RETURN 台账、发 order.refunded Outbox 事件、
 * Redis 槽位转 R|orderNo（不可再次购买）。
 */
public interface SeckillRefundService {

    void refundPaidOrderForAfterSale(String orderNo,
                                     Long userId,
                                     String afterSaleTicketNo,
                                     String remark);
}
