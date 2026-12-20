package com.chx.saleswithagent.Config;

import com.chx.saleswithagent.Mq.SeckillSystemFailureHandler;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;

/**
 * 秒杀资格事件消费者 Kafka 配置（与 Outbox 的 Kafka 模式共用同一组
 * producer/consumer 工厂和 KafkaTemplate，只在 app.outbox.mode=kafka 时生效）。
 *
 * 与 Outbox 默认消费者（order-events，重试 2 次/进 order-events.DLT）分开：
 * - topic：seckill.qualified.v1（key = qualificationId）
 * - 消费组：seckill-order-consumer
 * - 重试：3 次，退避 1s/2s/4s，仍失败进入 seckill.qualified.dlq.v1
 * - 至少一次投递，业务幂等由 SeckillOrderService/数据库唯一键保证
 */
@Configuration
@ConditionalOnProperty(name = "app.outbox.mode", havingValue = "kafka")
public class SeckillKafkaConfig {

    @Bean
    public NewTopic seckillQualifiedTopic(
            @Value("${app.seckill.qualified-topic:seckill.qualified.v1}") String topic,
            @Value("${app.kafka.partitions:3}") int partitions,
            @Value("${app.kafka.replicas:1}") int replicas) {
        return new NewTopic(topic, partitions, (short) replicas);
    }

    @Bean
    public NewTopic seckillQualifiedDltTopic(
            @Value("${app.seckill.qualified-dlt-topic:seckill.qualified.dlq.v1}") String topic,
            @Value("${app.kafka.replicas:1}") int replicas) {
        return new NewTopic(topic, 1, (short) replicas);
    }

    /**
     * 秒杀专用监听容器工厂：失败重试 3 次（1s/2s/4s）后投递到秒杀 DLT。
     * 不单独声明 CommonErrorHandler Bean，避免和 Outbox 的 error handler 形成同类型歧义。
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> seckillKafkaListenerContainerFactory(
            ConsumerFactory<String, String> consumerFactory,
            KafkaTemplate<String, String> kafkaTemplate,
            SeckillSystemFailureHandler systemFailureHandler,
            @Value("${app.seckill.qualified-dlt-topic:seckill.qualified.dlq.v1}") String dltTopic) {
        DeadLetterPublishingRecoverer dltRecoverer = new DeadLetterPublishingRecoverer(
                kafkaTemplate,
                (record, exception) -> new TopicPartition(dltTopic, -1));
        // 重试耗尽后先把资格判失败并释放库存（活动进行中回活动池/已结束退商品库存），再投递 DLT
        ConsumerRecordRecoverer recoverer = (record, exception) -> {
            systemFailureHandler.handle(record, exception);
            dltRecoverer.accept(record, exception);
        };
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(3);
        backOff.setInitialInterval(1000L);
        backOff.setMultiplier(2.0);
        CommonErrorHandler errorHandler = new DefaultErrorHandler(recoverer, backOff);

        ConcurrentKafkaListenerContainerFactory<String, String> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory);
        factory.setCommonErrorHandler(errorHandler);
        factory.setMissingTopicsFatal(false);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.RECORD);
        return factory;
    }
}
