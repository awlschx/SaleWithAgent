package com.chx.saleswithagent.Listener;

import com.chx.saleswithagent.Common.TraceContext;
import com.chx.saleswithagent.DTO.SeckillQualifiedEvent;
import com.chx.saleswithagent.Outbox.KafkaEventHeaders;
import com.chx.saleswithagent.Service.SeckillOrderService;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;

/**
 * 秒杀资格事件 Kafka 消费者：把资格事件交给 SeckillOrderService 幂等落“待支付”秒杀单。
 *
 * - 只消费 seckill.qualified.v1（key=qualificationId）；
 * - 异常不在这里吞掉，交给 seckillKafkaListenerContainerFactory 的重试/DLT 策略；
 * - trace_id 头存在时恢复 MDC，沿用项目异步链路排障方式；
 * - 与 Outbox 的 KafkaOrderEventListener 一样，只在 app.outbox.mode=kafka 时启用。
 */
@Component
@ConditionalOnProperty(name = "app.outbox.mode", havingValue = "kafka")
@Slf4j
public class SeckillQualifiedConsumer {

    private final ObjectMapper objectMapper;
    private final SeckillOrderService seckillOrderService;

    public SeckillQualifiedConsumer(ObjectMapper objectMapper,
                                    SeckillOrderService seckillOrderService) {
        this.objectMapper = objectMapper;
        this.seckillOrderService = seckillOrderService;
    }

    @KafkaListener(
            topics = "${app.seckill.qualified-topic:seckill.qualified.v1}",
            groupId = "${app.seckill.consumer-group:seckill-order-consumer}",
            containerFactory = "seckillKafkaListenerContainerFactory")
    public void onMessage(ConsumerRecord<String, String> record) throws Exception {
        String traceId = header(record, KafkaEventHeaders.TRACE_ID);
        try (TraceContext.Scope ignored = TraceContext.withTraceId(traceId)) {
            if (record.value() == null || record.value().isBlank()) {
                throw new IllegalArgumentException("seckill qualified event payload is empty");
            }
            SeckillQualifiedEvent event =
                    objectMapper.readValue(record.value(), SeckillQualifiedEvent.class);
            if (event == null) {
                throw new IllegalArgumentException("seckill qualified event payload is empty");
            }
            if (record.key() != null && !record.key().isBlank()
                    && event.getQualificationId() != null
                    && !record.key().equals(event.getQualificationId())) {
                throw new IllegalArgumentException("seckill qualified event key mismatch: key=" +
                        record.key() + " qualificationId=" + event.getQualificationId());
            }

            log.info("kafka received seckill qualified event qualificationId={} activityId={} productId={} " +
                            "userId={} partition={} offset={}",
                    event.getQualificationId(), event.getActivityId(), event.getProductId(),
                    event.getUserId(), record.partition(), record.offset());
            seckillOrderService.handleQualified(event);
        }
    }

    private String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
