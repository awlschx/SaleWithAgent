package com.chx.saleswithagent.Outbox;

import com.chx.saleswithagent.Common.TraceContext;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * Kafka 消费者适配器：把 Kafka 消息还原成 OutboxEvent，再交给原有消费者。
 *
 * 消费失败直接抛异常，由 Kafka error handler 重试并最终进入 DLT；
 * 幂等仍由各消费者的 consume_log 保证。
 */
@Component
@ConditionalOnProperty(name = "app.outbox.mode", havingValue = "kafka")
@Slf4j
public class KafkaOrderEventListener {

    private final OutboxMessageDispatcher dispatcher;

    public KafkaOrderEventListener(OutboxMessageDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @KafkaListener(
            topics = "${app.kafka.order-topic:order-events}",
            groupId = "${app.kafka.consumer-group:order-consumers}")
    public void onMessage(ConsumerRecord<String, String> record) throws Exception {
        OutboxEvent event = new OutboxEvent();
        event.setEventId(header(record, KafkaEventHeaders.EVENT_ID));
        event.setEventType(header(record, KafkaEventHeaders.EVENT_TYPE));
        event.setTraceId(header(record, KafkaEventHeaders.TRACE_ID));
        event.setAggregateId(record.key());
        event.setPayload(record.value());

        if (event.getEventId() == null || event.getEventType() == null) {
            throw new IllegalArgumentException(
                    "kafka event missing event_id/event_type headers: " + record.key());
        }

        try (TraceContext.Scope ignored = TraceContext.withTraceId(event.getTraceId())) {
            log.info("kafka received eventId={} type={} orderNo={} partition={} offset={}",
                    event.getEventId(), event.getEventType(), event.getAggregateId(),
                    record.partition(), record.offset());
            dispatcher.dispatch(event);
        }
    }

    private String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
