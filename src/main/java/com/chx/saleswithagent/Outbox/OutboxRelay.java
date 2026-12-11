package com.chx.saleswithagent.Outbox;

import com.chx.saleswithagent.Common.TraceContext;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Outbox 中继器：轮询 outbox_event → 通过 OutboxPublisher 投递。
 *
 * - in-process 模式：publisher 直接分发消费者，SENT 表示所有消费者成功；
 * - kafka 模式：publisher 等 broker ack，SENT 表示 broker 已接收，消费失败交给 Kafka 重试/DLT。
 */
@Component
@Slf4j
public class OutboxRelay {

    private final OutboxRepository outboxRepository;
    private final OutboxPublisher outboxPublisher;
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
                       OutboxPublisher outboxPublisher,
                       MeterRegistry meterRegistry) {
        this.outboxRepository = outboxRepository;
        this.outboxPublisher = outboxPublisher;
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
            publishOne(event);
        }
    }

    private void publishOne(OutboxEvent event) {
        try (TraceContext.Scope ignored = TraceContext.withTraceId(event.getTraceId())) {
            try {
                outboxPublisher.publish(event);
                int rows = outboxRepository.markSent(event.getId());
                if (rows == 1) {
                    meterRegistry.counter("outbox.relay.sent").increment();
                }
                return;
            } catch (Exception e) {
                String error = e.getClass().getSimpleName() + ": "
                        + (e.getMessage() == null ? "no message" : e.getMessage());

                int nextRetry = event.getRetryCount() + 1;
                if (nextRetry >= maxRetry) {
                    outboxRepository.markFailed(event.getId(), error);
                    meterRegistry.counter("outbox.relay.failed").increment();
                    log.error("outbox event moved to DLQ eventId={} type={} retry={} error={}",
                            event.getEventId(), event.getEventType(), nextRetry, error, e);
                    return;
                }

                int delaySeconds = backoffSeconds(nextRetry);
                outboxRepository.markRetry(event.getId(), nextRetry, delaySeconds, error);
                meterRegistry.counter("outbox.relay.retry").increment();
                log.warn("outbox event scheduled for retry eventId={} type={} retry={} delay={}s error={}",
                        event.getEventId(), event.getEventType(), nextRetry, delaySeconds, error, e);
            }
        }
    }

    /** 5s、10s、20s、40s……上限 300s，避免故障时把 DB 打满 */
    private int backoffSeconds(int retry) {
        return Math.min(300, 5 * (1 << Math.min(Math.max(retry - 1, 0), 6)));
    }
}
