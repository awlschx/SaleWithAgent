package com.chx.saleswithagent.Outbox;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kafka 画像事件 topic 路由单测：USER 聚合走 user-behavior-events，订单聚合仍走 order-events。
 * 不连接真实 Kafka broker（broker 联调需在启用 OUTBOX_MODE=kafka 的环境执行）。
 */
class KafkaOutboxPublisherTest {

    @Test
    void routesUserBehaviorEventsToProfileTopicAndOrderEventsToOrderTopic() throws Exception {
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> template = mock(KafkaTemplate.class);
        @SuppressWarnings("unchecked")
        SendResult<String, String> sendResult = mock(SendResult.class);
        RecordMetadata metadata = new RecordMetadata(
                new TopicPartition("any", 0), 0L, 0, 0, 0, 0);
        when(sendResult.getRecordMetadata()).thenReturn(metadata);
        when(template.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(sendResult));

        KafkaOutboxPublisher publisher = new KafkaOutboxPublisher(template);
        ReflectionTestUtils.setField(publisher, "topic", "order-events");
        ReflectionTestUtils.setField(publisher, "profileTopic", "user-behavior-events");
        ReflectionTestUtils.setField(publisher, "publishTimeoutSeconds", 1L);

        OutboxEvent order = new OutboxEvent();
        order.setEventId("e-order");
        order.setAggregateType(OutboxEventTypes.AGGREGATE_ORDER);
        order.setAggregateId("SG1");
        order.setEventType(OutboxEventTypes.ORDER_CREATED);
        order.setPayload("{}");
        publisher.publish(order);

        OutboxEvent behavior = new OutboxEvent();
        behavior.setEventId("e-user");
        behavior.setAggregateType(OutboxEventTypes.AGGREGATE_USER);
        behavior.setAggregateId("8");
        behavior.setEventType(OutboxEventTypes.USER_FAVORITE_ADDED);
        behavior.setPayload("{}");
        publisher.publish(behavior);

        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(template, org.mockito.Mockito.times(2)).send(captor.capture());
        assertEquals("order-events", captor.getAllValues().get(0).topic());
        assertEquals("user-behavior-events", captor.getAllValues().get(1).topic());
        assertEquals("8", captor.getAllValues().get(1).key());
    }
}
