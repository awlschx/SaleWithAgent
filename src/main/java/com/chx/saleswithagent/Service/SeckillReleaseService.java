package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.SeckillQualifiedEvent;
import com.chx.saleswithagent.VO.OrdersVO;

/**
 * 秒杀统一释放服务。
 *
 * 覆盖之前定稿的四类释放：
 * - 活动进行中系统失败（消费者重试耗尽）→ 资格 FAILED SYSTEM_BUSY，回活动池；
 * - 15 分钟支付超时 → 订单已取消、资格 RELEASED PAY_TIMEOUT，回活动池；
 * - 用户取消待支付订单 → 订单已取消、资格 RELEASED USER_CANCEL，回活动池；
 * - 活动结束 → 关待支付订单、回收活动池、在途失败，一律退商品库存。
 * 活动已结束（含 end_at 已过）时，任何释放都退商品库存。
 */
public interface SeckillReleaseService {

    /** 消费者终态失败：落失败资格并释放 1 件库存（活动进行中回池，已结束退商品库存） */
    void releaseQualifiedWithoutOrder(SeckillQualifiedEvent event, String reasonCode);

    /** 15 分钟支付超时关单（定时任务调用） */
    void closeTimeoutOrder(String orderNo);

    /** 用户主动取消待支付秒杀订单，返回取消后的订单详情 */
    OrdersVO cancelPendingOrder(String orderNo, Long userId);

    /** 活动结束：回收活动池剩余库存、关闭所有待支付订单、全部退回商品库存 */
    void endActivity(long activityId);

    /** 管理员手动提前结束：跳过 end_at 时间判断，但仍执行同一套回收/关单/台账/RDB 状态机 */
    void endActivityManually(long activityId);
}
