package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.SeckillQualifiedEvent;

/**
 * 秒杀落单服务：消费资格事件，幂等创建“待支付”秒杀单。
 */
public interface SeckillOrderService {

    void handleQualified(SeckillQualifiedEvent event);
}
