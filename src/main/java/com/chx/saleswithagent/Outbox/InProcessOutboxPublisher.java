package com.chx.saleswithagent.Outbox;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 进程内投递：默认模式，不需要外部 broker，适合本地开发和当前单体阶段。
 *
 * 消费者成功后才返回；任一消费者失败会抛异常，relay 负责 retry/DLQ。
 */
@Component
@ConditionalOnProperty(name = "app.outbox.mode", havingValue = "in-process", matchIfMissing = true)
public class InProcessOutboxPublisher implements OutboxPublisher {

    private final OutboxMessageDispatcher dispatcher;

    public InProcessOutboxPublisher(OutboxMessageDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Override
    public void publish(OutboxEvent event) throws Exception {
        dispatcher.dispatch(event);
    }
}
