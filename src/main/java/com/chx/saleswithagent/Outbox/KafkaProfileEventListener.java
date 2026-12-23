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
 * 画像行为 Kafka 监听适配器（仅在 app.outbox.mode=kafka 时启用）。
 * 独立 topic/消费组/容器工厂与 DLT，失败重试后进入 user-behavior-events.DLT；
 * 消费幂等由 ProfileBehaviorConsumer 的 consume_log 与事务保证。
 */
@Component
@ConditionalOnProperty(name = "app.outbox.mode", havingValue = "kafka")
@Slf4j
public class KafkaProfileEventListener {

    private final OutboxMessageDispatcher dispatcher;

    public KafkaProfileEventListener(OutboxMessageDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @KafkaListener(
            topics = "${app.kafka.profile-topic:user-behavior-events}",
            groupId = "${app.kafka.profile-consumer-group:profile-consumers}",
            containerFactory = "profileKafkaListenerContainerFactory")
    public void onMessage(ConsumerRecord<String, String> record) throws Exception {
        OutboxEvent event = new OutboxEvent();
        event.setEventId(header(record, KafkaEventHeaders.EVENT_ID));
        event.setEventType(header(record, KafkaEventHeaders.EVENT_TYPE));
        event.setTraceId(header(record, KafkaEventHeaders.TRACE_ID));
        event.setAggregateId(record.key());
        event.setPayload(record.value());

        if (event.getEventId() == null || event.getEventType() == null) {
            throw new IllegalArgumentException(
                    "kafka profile event missing event_id/event_type headers: " + record.key());
        }
        try (TraceContext.Scope ignored = TraceContext.withTraceId(event.getTraceId())) {
            log.info("kafka profile received eventId={} type={} partition={} offset={}",
                    event.getEventId(), event.getEventType(), record.partition(), record.offset());
            dispatcher.dispatch(event);
        }
    }

    private String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
