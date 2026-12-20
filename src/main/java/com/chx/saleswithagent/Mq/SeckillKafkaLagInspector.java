package com.chx.saleswithagent.Mq;

import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.ListOffsetsResult;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 卡住清扫用的 Kafka 消费组进度检查器（仅 kafka 模式装配）。
 *
 * 只有消费组已提交位点且所有分区的 lag 都为 0，才能说明“资格事件已经被 Kafka
 * 消费到当前水位（成功落单或已进 DLT）”；任何分区无已提交位点、消费组不存在、
 * broker 不可达或仍有 lag，都返回异常，清扫任务保守跳过。
 */
@Component
@ConditionalOnProperty(name = "app.outbox.mode", havingValue = "kafka")
public class SeckillKafkaLagInspector {

    private final Map<String, Object> adminProperties;
    private final String topic;
    private final String consumerGroup;
    private volatile AdminClient adminClient;

    public SeckillKafkaLagInspector(KafkaProperties kafkaProperties,
                                    @Value("${app.seckill.qualified-topic:seckill.qualified.v1}") String topic,
                                    @Value("${app.seckill.consumer-group:seckill-order-consumer}") String consumerGroup) {
        Map<String, Object> properties = new HashMap<>(kafkaProperties.buildAdminProperties());
        properties.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 3000);
        properties.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 5000);
        this.adminProperties = properties;
        this.topic = topic;
        this.consumerGroup = consumerGroup;
    }

    private AdminClient admin() {
        AdminClient current = adminClient;
        if (current == null) {
            synchronized (this) {
                current = adminClient;
                if (current == null) {
                    current = AdminClient.create(adminProperties);
                    adminClient = current;
                }
            }
        }
        return current;
    }

    /**
     * @return 消费组所有分区当前 lag 总和；无法确认时抛 IllegalStateException
     */
    public long consumerLag() throws Exception {
        AdminClient adminClient = admin();
        Map<String, TopicDescription> descriptions = adminClient
                .describeTopics(List.of(topic))
                .allTopicNames()
                .get(5, TimeUnit.SECONDS);
        TopicDescription description = descriptions.get(topic);
        if (description == null) {
            throw new IllegalStateException("秒杀 topic 不存在: " + topic);
        }
        List<TopicPartition> partitions = description.partitions().stream()
                .map(partition -> new TopicPartition(topic, partition.partition()))
                .toList();
        if (partitions.isEmpty()) {
            return 0L;
        }

        Map<TopicPartition, OffsetAndMetadata> committedOffsets = adminClient
                .listConsumerGroupOffsets(consumerGroup)
                .partitionsToOffsetAndMetadata()
                .get(5, TimeUnit.SECONDS);
        if (committedOffsets == null || committedOffsets.isEmpty()) {
            throw new IllegalStateException("秒杀消费组尚无已提交位点: " + consumerGroup);
        }

        Map<TopicPartition, OffsetSpec> offsetRequest = new HashMap<>();
        for (TopicPartition partition : partitions) {
            offsetRequest.put(partition, OffsetSpec.latest());
        }
        ListOffsetsResult offsetsResult = adminClient.listOffsets(offsetRequest);
        Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> endOffsets =
                offsetsResult.all().get(5, TimeUnit.SECONDS);

        long totalLag = 0L;
        for (TopicPartition partition : partitions) {
            ListOffsetsResult.ListOffsetsResultInfo endInfo = endOffsets.get(partition);
            long endOffset = endInfo == null ? 0L : endInfo.offset();
            OffsetAndMetadata committed = committedOffsets.get(partition);
            if (committed == null) {
                if (endOffset > 0) {
                    throw new IllegalStateException(
                            "秒杀消费组分区无已提交位点 topic=" + topic + " partition=" + partition.partition());
                }
                continue;
            }
            totalLag += Math.max(0L, endOffset - committed.offset());
        }
        return totalLag;
    }

    @PreDestroy
    public void close() {
        AdminClient current = adminClient;
        if (current == null) {
            return;
        }
        try {
            current.close(Duration.ofSeconds(2));
        } catch (Exception ignored) {
            // 关闭阶段忽略
        }
    }
}
