package com.chx.saleswithagent.Mq;

import com.chx.saleswithagent.DTO.SeckillQualifiedEvent;
import com.chx.saleswithagent.Service.SeckillReleaseService;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * 秒杀资格消息在消费者重试耗尽后的系统失败处理。
 *
 * 由 SeckillKafkaConfig 的自定义 recoverer 在投递 DLT 之前调用：
 * 解析原消息中的资格事件，调用统一释放服务把资格判失败（SYSTEM_BUSY）并释放库存
 * （活动进行中回活动池，活动已结束退商品库存）。释放失败只记录日志，仍继续投递 DLT，
 * 避免毒消息卡住消费；释放失败的库存留给后续卡住清扫/对账处理。
 */
@Component
@Slf4j
public class SeckillSystemFailureHandler {

    private final ObjectMapper objectMapper;
    private final SeckillReleaseService seckillReleaseService;

    public SeckillSystemFailureHandler(ObjectMapper objectMapper,
                                       SeckillReleaseService seckillReleaseService) {
        this.objectMapper = objectMapper;
        this.seckillReleaseService = seckillReleaseService;
    }

    public void handle(ConsumerRecord<?, ?> record, Exception cause) {
        Object value = record.value();
        if (!(value instanceof String payload) || payload.isBlank()) {
            log.error("秒杀资格消息重试耗尽但消息体不是可解析字符串，无法释放库存 key={} error={}",
                    record.key(), cause == null ? null : cause.toString());
            return;
        }
        try {
            SeckillQualifiedEvent event = objectMapper.readValue(payload, SeckillQualifiedEvent.class);
            if (event == null) {
                log.error("秒杀资格消息重试耗尽但消息体为空，无法释放库存 key={}", record.key());
                return;
            }
            seckillReleaseService.releaseQualifiedWithoutOrder(event, "SYSTEM_BUSY");
        } catch (Exception e) {
            log.error("秒杀资格消息系统失败释放库存失败 key={} cause={}",
                    record.key(), cause == null ? null : cause.toString(), e);
        }
    }
}
