package com.chx.saleswithagent.Outbox;

import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Kafka 投递实现。
 *
 * 关键：send().get() 等到 broker ack 才返回；只有返回成功，relay 才会把 outbox 标记 SENT。
 */
@Component
@ConditionalOnProperty(name = "app.outbox.mode", havingValue = "kafka")
@Slf4j
public class KafkaOutboxPublisher implements OutboxPublisher {

    private final KafkaTemplate<String, String> kafkaTemplate;

    @Value("${app.kafka.order-topic:order-events}")
    private String topic;

    @Value("${app.kafka.profile-topic:user-behavior-events}")
    private String profileTopic;

    @Value("${app.outbox.publish-timeout-seconds:10}")
    private long publishTimeoutSeconds;

    public KafkaOutboxPublisher(KafkaTemplate<String, String> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    @Override
    public void publish(OutboxEvent event) throws Exception {
        String targetTopic = OutboxEventTypes.AGGREGATE_USER.equals(event.getAggregateType())
                ? profileTopic : topic;
        ProducerRecord<String, String> record =
                new ProducerRecord<>(targetTopic, event.getAggregateId(), event.getPayload());

        record.headers().add(KafkaEventHeaders.EVENT_ID,
                event.getEventId().getBytes(StandardCharsets.UTF_8));
        record.headers().add(KafkaEventHeaders.EVENT_TYPE,
                event.getEventType().getBytes(StandardCharsets.UTF_8));
        record.headers().add(KafkaEventHeaders.VERSION,
                KafkaEventHeaders.VERSION_VALUE.getBytes(StandardCharsets.UTF_8));
        if (event.getTraceId() != null) {
            record.headers().add(KafkaEventHeaders.TRACE_ID,
                    event.getTraceId().getBytes(StandardCharsets.UTF_8));
        }

        SendResult<String, String> result =
                kafkaTemplate.send(record).get(publishTimeoutSeconds, TimeUnit.SECONDS);

        log.info("kafka published eventId={} type={} aggregateId={} topic={} partition={} offset={}",
                event.getEventId(), event.getEventType(), event.getAggregateId(), targetTopic,
                result.getRecordMetadata().partition(), result.getRecordMetadata().offset());
    }
}
