package com.chx.saleswithagent.Outbox;

import com.chx.saleswithagent.Common.TraceContext;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 事件分发器：按 eventTypes() 把事件交给对应消费者。
 *
 * 进程内模式由 InProcessOutboxPublisher 调用；Kafka 模式由 listener 调用。
 * 消费者失败会向上抛出，由 relay（进程内）或 Kafka error handler（MQ）负责重试。
 */
@Component
@Slf4j
public class OutboxMessageDispatcher {

    private final List<OutboxConsumer> consumers;
    private final MeterRegistry meterRegistry;

    public OutboxMessageDispatcher(List<OutboxConsumer> consumers, MeterRegistry meterRegistry) {
        this.consumers = consumers;
        this.meterRegistry = meterRegistry;
    }

    public void dispatch(OutboxEvent event) throws Exception {
        try (TraceContext.Scope ignored = TraceContext.withTraceId(event.getTraceId())) {
            boolean matched = false;
            Exception firstError = null;

            for (OutboxConsumer consumer : consumers) {
                if (!consumer.eventTypes().contains(event.getEventType())) {
                    continue;
                }
                matched = true;
                try {
                    consumer.consume(event);
                } catch (Exception e) {
                    meterRegistry.counter("outbox.consumer.errors", "consumer", consumer.name()).increment();
                    log.error("outbox consumer failed eventId={} type={} consumer={}",
                            event.getEventId(), event.getEventType(), consumer.name(), e);
                    if (firstError == null) {
                        firstError = e;
                    }
                }
            }

            if (!matched) {
                log.warn("outbox event has no consumer eventId={} type={}",
                        event.getEventId(), event.getEventType());
            }
            if (firstError != null) {
                throw firstError;
            }
        }
    }
}
