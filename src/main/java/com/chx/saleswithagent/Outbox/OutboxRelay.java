package com.chx.saleswithagent.Outbox;

import com.chx.saleswithagent.Common.TraceContext;
import com.chx.saleswithagent.Repository.FailureEventRepository;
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
    private final FailureEventRepository failureEventRepository;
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
                       FailureEventRepository failureEventRepository,
                       MeterRegistry meterRegistry) {
        this.outboxRepository = outboxRepository;
        this.outboxPublisher = outboxPublisher;
        this.failureEventRepository = failureEventRepository;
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

        String leaseToken = events.getFirst().getLeaseToken();
        for (int i = 0; i < events.size(); i++) {
            // 串行投递可能超过租约：每开始下一条前续租“当前及剩余事件”，
            // 避免后续事件尚未处理就被其他实例按过期租约重新领取。
            List<Long> remainingIds = events.subList(i, events.size()).stream()
                    .map(OutboxEvent::getId).toList();
            int renewed = outboxRepository.renewLease(remainingIds, leaseToken, lockSeconds);
            if (renewed != remainingIds.size()) {
                meterRegistry.counter("outbox.relay.lease_lost").increment();
                log.warn("outbox lease lost before publish, stop batch leaseToken={} renewed={} remaining={}",
                        leaseToken, renewed, remainingIds.size());
                return;
            }
            publishOne(events.get(i), leaseToken);
        }
    }

    private void publishOne(OutboxEvent event, String leaseToken) {
        try (TraceContext.Scope ignored = TraceContext.withTraceId(event.getTraceId())) {
            try {
                outboxPublisher.publish(event);
                int rows = outboxRepository.markSent(event.getId(), leaseToken);
                if (rows == 1) {
                    meterRegistry.counter("outbox.relay.sent").increment();
                    resolveDeadLetterIfAny(event);
                } else {
                    // 发布期间租约过期并被其他实例接管：不再覆盖新持有者状态，靠消费幂等兜底
                    meterRegistry.counter("outbox.relay.lease_lost").increment();
                    log.warn("outbox markSent skipped (lease lost) eventId={} type={}",
                            event.getEventId(), event.getEventType());
                }
                return;
            } catch (Exception e) {
                String error = e.getClass().getSimpleName() + ": "
                        + (e.getMessage() == null ? "no message" : e.getMessage());

                int nextRetry = event.getRetryCount() + 1;
                if (nextRetry >= maxRetry) {
                    int rows = outboxRepository.markFailed(event.getId(), leaseToken, error);
                    if (rows == 1) {
                        meterRegistry.counter("outbox.relay.failed").increment();
                        registerDeadLetter(event, error);
                        log.error("outbox event moved to DLQ eventId={} type={} retry={} error={}",
                                event.getEventId(), event.getEventType(), nextRetry, error, e);
                    } else {
                        meterRegistry.counter("outbox.relay.lease_lost").increment();
                        log.warn("outbox markFailed skipped (lease lost) eventId={} type={}",
                                event.getEventId(), event.getEventType());
                    }
                    return;
                }

                int delaySeconds = backoffSeconds(nextRetry);
                int rows = outboxRepository.markRetry(event.getId(), leaseToken, nextRetry, delaySeconds, error);
                if (rows == 1) {
                    meterRegistry.counter("outbox.relay.retry").increment();
                    log.warn("outbox event scheduled for retry eventId={} type={} retry={} delay={}s error={}",
                            event.getEventId(), event.getEventType(), nextRetry, delaySeconds, error, e);
                } else {
                    meterRegistry.counter("outbox.relay.lease_lost").increment();
                    log.warn("outbox markRetry skipped (lease lost) eventId={} type={}",
                            event.getEventId(), event.getEventType());
                }
            }
        }
    }

    /** 失败事件统一登记到死信表，供管理端查询/重放/审计；登记失败不影响主流程状态。 */
    private void registerDeadLetter(OutboxEvent event, String error) {
        try {
            failureEventRepository.registerOutboxFailure(event, error);
        } catch (Exception registerError) {
            log.warn("register outbox dead letter failed eventId={} err={}",
                    event.getEventId(), registerError.toString());
        }
    }

    /** 重放或重试投递成功后收口死信表，避免管理端与告警计数长期残留 REPLAYED。 */
    private void resolveDeadLetterIfAny(OutboxEvent event) {
        try {
            int resolved = failureEventRepository.markResolvedByOutboxEventId(
                    event.getEventId(), "OUTBOX_SENT");
            if (resolved > 0) {
                log.info("outbox dead letter auto-resolved eventId={} type={}",
                        event.getEventId(), event.getEventType());
            }
        } catch (Exception resolveError) {
            log.warn("resolve outbox dead letter failed eventId={} err={}",
                    event.getEventId(), resolveError.toString());
        }
    }

    /** 5s、10s、20s、40s……上限 300s，避免故障时把 DB 打满 */
    private int backoffSeconds(int retry) {
        return Math.min(300, 5 * (1 << Math.min(Math.max(retry - 1, 0), 6)));
    }
}
