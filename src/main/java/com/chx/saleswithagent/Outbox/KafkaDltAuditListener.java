package com.chx.saleswithagent.Outbox;

import com.chx.saleswithagent.Repository.FailureEventRepository;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * Kafka DLT 审计监听：把订单/画像/秒杀死信统一登记到 dead_letter_event，
 * 让运维可以查询、做一致性校验并人工重放；只登记，不执行任何业务补偿。
 */
@Component
@ConditionalOnProperty(name = "app.outbox.mode", havingValue = "kafka")
@Slf4j
public class KafkaDltAuditListener {

    private static final String DLT_ORIGINAL_TOPIC = "kafka_dlt-original-topic";
    private static final String DLT_ORIGINAL_PARTITION = "kafka_dlt-original-partition";
    private static final String DLT_ORIGINAL_OFFSET = "kafka_dlt-original-offset";
    private static final String DLT_EXCEPTION_MESSAGE = "kafka_dlt-exception-message";

    private final FailureEventRepository failureEventRepository;

    public KafkaDltAuditListener(FailureEventRepository failureEventRepository) {
        this.failureEventRepository = failureEventRepository;
    }

    @KafkaListener(
            topics = {
                    "${app.kafka.dlt-topic:order-events.DLT}",
                    "${app.kafka.profile-dlt-topic:user-behavior-events.DLT}",
                    "${app.seckill.qualified-dlt-topic:seckill.qualified.dlq.v1}"
            },
            groupId = "${app.kafka.dlt-consumer-group:dlt-auditors}",
            containerFactory = "dltAuditKafkaListenerContainerFactory")
    public void onMessage(ConsumerRecord<String, String> record) {
        String eventId = header(record, KafkaEventHeaders.EVENT_ID);
        String eventType = header(record, KafkaEventHeaders.EVENT_TYPE);
        String traceId = header(record, KafkaEventHeaders.TRACE_ID);
        String originalTopic = header(record, DLT_ORIGINAL_TOPIC);
        Integer originalPartition = parseInt(header(record, DLT_ORIGINAL_PARTITION));
        Long originalOffset = parseLong(header(record, DLT_ORIGINAL_OFFSET));
        String errorMessage = header(record, DLT_EXCEPTION_MESSAGE);
        try {
            failureEventRepository.registerKafkaDlt(
                    record.topic(), record.partition(), record.offset(), record.key(), record.value(),
                    originalTopic, originalPartition, originalOffset,
                    eventId, eventType, record.key(), traceId, errorMessage);
            log.warn("kafka DLT audited topic={} partition={} offset={} eventId={} type={}",
                    record.topic(), record.partition(), record.offset(), eventId, eventType);
        } catch (Exception e) {
            // 审计失败不能导致 DLT 无限重投；错误由日志 + 死信告警/人工巡检兜底
            log.error("kafka DLT audit failed topic={} partition={} offset={} eventId={}",
                    record.topic(), record.partition(), record.offset(), eventId, e);
        }
    }

    private String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null || header.value() == null
                ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private Integer parseInt(String value) {
        try {
            return value == null || value.isBlank() ? null : Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Long parseLong(String value) {
        try {
            return value == null || value.isBlank() ? null : Long.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
