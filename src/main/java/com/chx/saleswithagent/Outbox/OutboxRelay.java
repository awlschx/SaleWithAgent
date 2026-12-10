package com.chx.saleswithagent.Outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Outbox 中继器：轮询 outbox_event → 分发给订阅该事件的消费者。
 *
 * 当前阶段用应用内消费者模拟 MQ 投递，目的是先把“可靠事件 + 幂等消费 + 重试 + DLQ”
 * 这套语义跑通；接 RocketMQ/Kafka 时，把 dispatch 换成 publish，消费者改成 listener 即可。
 */
@Component
@Slf4j
public class OutboxRelay {

    private final OutboxRepository outboxRepository;
    private final List<OutboxConsumer> consumers;
    private final MeterRegistry meterRegistry;

    @Value("${app.outbox.enabled:true}")
    private boolean enabled;

    @Value("${app.outbox.batch-size:50}")
    private int batchSize;

    @Value("${app.outbox.lock-seconds:60}")
    private int lockSeconds;

    @Value("${app.outbox.max-retry:8}")
    private int maxRetry;

    public OutboxRelay(OutboxRepository outboxRepository,
                       List<OutboxConsumer> consumers,
                       MeterRegistry meterRegistry) {
        this.outboxRepository = outboxRepository;
        this.consumers = consumers;
        this.meterRegistry = meterRegistry;

        Gauge.builder("outbox.backlog", outboxRepository, repo -> {
            try {
                return (double) repo.countPending();
            } catch (Exception e) {
                return -1d;
            }
        }).description("待投递 + 处理中的 outbox 事件数").register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${app.outbox.relay-delay-ms:1000}",
            initialDelayString = "${app.outbox.initial-delay-ms:2000}")
    public void relay() {
        if (!enabled) {
            return;
        }

        List<OutboxEvent> events;
        try {
            events = outboxRepository.claimBatch(batchSize, lockSeconds);
        } catch (Exception e) {
            log.error("outbox claim failed", e);
            return;
        }
        if (events.isEmpty()) {
            return;
        }

        for (OutboxEvent event : events) {
            dispatchOne(event);
        }
    }

    private void dispatchOne(OutboxEvent event) {
        boolean matched = false;
        boolean failed = false;
        String firstError = null;

        for (OutboxConsumer consumer : consumers) {
            if (!consumer.eventTypes().contains(event.getEventType())) {
                continue;
            }
            matched = true;
            try {
                consumer.consume(event);
            } catch (Exception e) {
                // 一个消费者失败不影响其它消费者继续尝试；失败者靠 consume_log 在重试时补做
                failed = true;
                if (firstError == null) {
                    firstError = e.getClass().getSimpleName() + ": "
                            + (e.getMessage() == null ? "no message" : e.getMessage());
                }
                meterRegistry.counter("outbox.consumer.errors", "consumer", consumer.name()).increment();
                log.error("outbox consumer failed eventId={} type={} consumer={}",
                        event.getEventId(), event.getEventType(), consumer.name(), e);
            }
        }

        if (!matched) {
            log.warn("outbox event has no consumer, mark sent eventId={} type={}",
                    event.getEventId(), event.getEventType());
            outboxRepository.markSent(event.getId());
            return;
        }

        if (!failed) {
            int rows = outboxRepository.markSent(event.getId());
            if (rows == 1) {
                meterRegistry.counter("outbox.relay.sent").increment();
            }
            return;
        }

        int nextRetry = event.getRetryCount() + 1;
        if (nextRetry >= maxRetry) {
            outboxRepository.markFailed(event.getId(), firstError);
            meterRegistry.counter("outbox.relay.failed").increment();
            log.error("outbox event moved to DLQ eventId={} type={} retry={} error={}",
                    event.getEventId(), event.getEventType(), nextRetry, firstError);
            return;
        }

        int delaySeconds = backoffSeconds(nextRetry);
        outboxRepository.markRetry(event.getId(), nextRetry, delaySeconds, firstError);
        meterRegistry.counter("outbox.relay.retry").increment();
        log.warn("outbox event scheduled for retry eventId={} type={} retry={} delay={}s error={}",
                event.getEventId(), event.getEventType(), nextRetry, delaySeconds, firstError);
    }

    /** 5s、10s、20s、40s……上限 300s，避免故障时把 DB 打满 */
    private int backoffSeconds(int retry) {
        return Math.min(300, 5 * (1 << Math.min(Math.max(retry - 1, 0), 6)));
    }
}
