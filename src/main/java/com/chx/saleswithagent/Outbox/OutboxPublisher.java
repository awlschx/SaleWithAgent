package com.chx.saleswithagent.Outbox;

/**
 * Outbox 投递端口。
 *
 * 进程内模式：直接分发消费者；Kafka/RocketMQ 模式：把事件 publish 到 broker。
 * relay 只依赖这个接口，不关心底层是内存、Kafka 还是 RocketMQ。
 */
public interface OutboxPublisher {

    /**
     * 投递一条事件。正常返回代表投递成功（Kafka 模式下必须等到 broker ack）；
     * 抛异常代表投递失败，relay 会按重试策略处理。
     */
    void publish(OutboxEvent event) throws Exception;
}
