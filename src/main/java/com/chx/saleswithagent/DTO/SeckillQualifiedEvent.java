package com.chx.saleswithagent.DTO;

import lombok.Data;

/**
 * 秒杀资格事件（Redis Stream 中继转发到 Kafka 的消息体）。
 *
 * topic: app.seckill.qualified-topic（默认 seckill.qualified.v1）
 * key:   qualificationId（同一资格的重复投递进入同一分区，消费端再做幂等）
 *
 * 事件字段与之前定稿的契约保持一致：qualificationId / activityId / productId / userId /
 * acceptedAt / addressId。acceptedAt 当前只做审计/日志，不参与落单决策；是否已过活动结束
 * 时间以消费时服务端时间与活动 end_at 比较为准（活动结束瞬间仍在途的资格要判失败退商品库存）。
 */
@Data
public class SeckillQualifiedEvent {

    /** 资格 id，同时是订单幂等键（orders.idempotency_key / seckill_qualification_id） */
    private String qualificationId;

    private Long activityId;

    private Long productId;

    private Long userId;

    /** 受理时间（ISO-8601 字符串，或由后续中继统一格式；本消费者不依赖它决策） */
    private String acceptedAt;

    /** 收货地址 id（提交时选定，落单时按 id + userId 校验并做地址快照） */
    private Long addressId;
}
