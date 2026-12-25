package com.chx.saleswithagent.Outbox;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/**
 * Kafka 模式配置：topic、监听容器、错误处理与 DLT。
 *
 * 只有 app.outbox.mode=kafka 时才生效；in-process 模式完全不连 Kafka。
 */
@Configuration
@EnableKafka
@ConditionalOnProperty(name = "app.outbox.mode", havingValue = "kafka")
public class KafkaOutboxConfig {

    /*
     * 显式声明 String/String 的 producer/consumer 工厂。
     * Boot 4 的默认 KafkaTemplate 是 KafkaTemplate<?, ?>，按 KafkaTemplate<String,String>
     * 注入会匹配不上；这里用自己的类型化 Bean，同时让 Boot 的默认 Bean 退让。
     */
    @Bean
    public ProducerFactory<String, String> kafkaProducerFactory(KafkaProperties properties) {
        return new DefaultKafkaProducerFactory<>(properties.buildProducerProperties());
    }

    @Bean
    public ConsumerFactory<String, String> kafkaConsumerFactory(KafkaProperties properties) {
        return new DefaultKafkaConsumerFactory<>(properties.buildConsumerProperties());
    }

    @Bean
    public KafkaTemplate<String, String> kafkaTemplate(ProducerFactory<String, String> kafkaProducerFactory) {
        return new KafkaTemplate<>(kafkaProducerFactory);
    }

    @Bean
    public NewTopic orderEventsTopic(
            @Value("${app.kafka.order-topic:order-events}") String topic,
            @Value("${app.kafka.partitions:3}") int partitions,
            @Value("${app.kafka.replicas:1}") int replicas) {
        return new NewTopic(topic, partitions, (short) replicas);
    }

    @Bean
    public NewTopic orderEventsDltTopic(
            @Value("${app.kafka.dlt-topic:order-events.DLT}") String topic,
            @Value("${app.kafka.replicas:1}") int replicas) {
        return new NewTopic(topic, 1, (short) replicas);
    }

    /** 画像行为事件独立 topic：与订单事件消费者组/重试/DLT 隔离，便于单独扩缩容与看 lag。 */
    @Bean
    public NewTopic profileEventsTopic(
            @Value("${app.kafka.profile-topic:user-behavior-events}") String topic,
            @Value("${app.kafka.partitions:3}") int partitions,
            @Value("${app.kafka.replicas:1}") int replicas) {
        return new NewTopic(topic, partitions, (short) replicas);
    }

    @Bean
    public NewTopic profileEventsDltTopic(
            @Value("${app.kafka.profile-dlt-topic:user-behavior-events.DLT}") String topic,
            @Value("${app.kafka.replicas:1}") int replicas) {
        return new NewTopic(topic, 1, (short) replicas);
    }

    /**
     * 消费失败重试 2 次（间隔 1s），仍失败则投递到 DLT。
     * 注意：Outbox 的 SENT 只代表 broker 已接收，消费侧失败由这里负责。
     */
    @Bean
    public CommonErrorHandler kafkaErrorHandler(
            KafkaTemplate<String, String> kafkaTemplate,
            @Value("${app.kafka.dlt-topic:order-events.DLT}") String dltTopic) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                kafkaTemplate,
                (record, exception) -> new TopicPartition(dltTopic, -1));
        return new DefaultErrorHandler(recoverer, new FixedBackOff(1000L, 2L));
    }

    /**
     * 自定义监听容器工厂，把上面的 error handler 挂上去；Boot 的默认工厂会因此退让。
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> kafkaListenerContainerFactory(
            ConsumerFactory<String, String> consumerFactory,
            CommonErrorHandler kafkaErrorHandler) {
        ConcurrentKafkaListenerContainerFactory<String, String> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory);
        factory.setCommonErrorHandler(kafkaErrorHandler);
        factory.setMissingTopicsFatal(false);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.RECORD);
        return factory;
    }

    /**
     * 死信审计监听容器：只负责把 DLT 消息登记到 dead_letter_event，消费失败不再继续投递 DLT，
     * 避免 DLT 消费失败形成无限循环；审计失败由容器日志 + 告警兜底。
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> dltAuditKafkaListenerContainerFactory(
            ConsumerFactory<String, String> consumerFactory) {
        ConcurrentKafkaListenerContainerFactory<String, String> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory);
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(
                (record, exception) -> { }, new FixedBackOff(0L, 0L));
        factory.setCommonErrorHandler(errorHandler);
        factory.setMissingTopicsFatal(false);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.RECORD);
        return factory;
    }

    /**
     * 画像事件独立监听容器工厂：使用独立 DLT（user-behavior-events.DLT），不与订单 DLT 混用。
     * 不单独声明 CommonErrorHandler Bean，避免与现有 kafkaErrorHandler 形成同类型歧义。
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> profileKafkaListenerContainerFactory(
            ConsumerFactory<String, String> consumerFactory,
            KafkaTemplate<String, String> kafkaTemplate,
            @Value("${app.kafka.profile-dlt-topic:user-behavior-events.DLT}") String dltTopic) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                kafkaTemplate,
                (record, exception) -> new TopicPartition(dltTopic, -1));
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer, new FixedBackOff(1000L, 2L));
        ConcurrentKafkaListenerContainerFactory<String, String> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory);
        factory.setCommonErrorHandler(errorHandler);
        factory.setMissingTopicsFatal(false);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.RECORD);
        return factory;
    }
}
