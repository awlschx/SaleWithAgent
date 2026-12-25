package com.chx.saleswithagent.Mq;

import com.chx.saleswithagent.Common.SeckillRedisKeys;
import com.chx.saleswithagent.Repository.SeckillOrderRepository;
import com.chx.saleswithagent.Service.SeckillCircuitBreaker;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 秒杀动态熔断健康探测器（仅 Kafka 模式）。
 *
 * <p>独立单线程调度，避免 AdminClient/Redis 探测超时阻塞其它 @Scheduled 任务。
 * 观测项：Kafka 消费组 lag（含 broker/consumer group 可用性）、Redis Stream relay pending 数。
 * Kafka/Redis 探测失败或积压超阈值均上报熔断器；恢复由熔断器冷却+连续健康次数决定。
 */
@Component
@ConditionalOnProperty(name = "app.outbox.mode", havingValue = "kafka")
@Slf4j
public class SeckillCircuitMonitor {

    @Resource
    private SeckillCircuitBreaker circuitBreaker;
    @Resource
    private SeckillKafkaLagInspector lagInspector;
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private SeckillOrderRepository seckillOrderRepository;

    @Value("${app.seckill.circuit.scan-ms:5000}")
    private long scanMs = 5000;
    @Value("${app.seckill.circuit.initial-delay-ms:15000}")
    private long initialDelayMs = 15000;
    @Value("${app.seckill.relay-group:relay}")
    private String relayGroup;

    private ScheduledExecutorService scheduler;

    @PostConstruct
    void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "seckill-circuit-monitor");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::probe, Math.max(1000, initialDelayMs),
                Math.max(1000, scanMs), TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /** 单次探测（测试/排障可直接调用）。 */
    public void probe() {
        if (!circuitBreaker.enabled()) {
            return;
        }
        boolean healthy = true;
        String reason = null;
        long kafkaLag = -1;
        long pending = -1;
        try {
            kafkaLag = lagInspector.consumerLagForCircuit();
            if (kafkaLag > circuitBreaker.lagThreshold()) {
                healthy = false;
                reason = "kafka_lag:" + kafkaLag;
            }
        } catch (Exception e) {
            healthy = false;
            reason = "kafka_unavailable:" + e.getClass().getSimpleName();
            log.warn("秒杀熔断探测 Kafka 失败: {}", e.toString());
        }
        try {
            pending = pendingStreamMessages(circuitBreaker.streamPendingThreshold());
            if (pending > circuitBreaker.streamPendingThreshold()) {
                healthy = false;
                reason = reason == null ? "stream_pending:" + pending : reason + ",stream_pending:" + pending;
            }
        } catch (Exception e) {
            healthy = false;
            reason = reason == null ? "redis_unavailable:" + e.getClass().getSimpleName()
                    : reason + ",redis_unavailable:" + e.getClass().getSimpleName();
            log.warn("秒杀熔断探测 Redis Stream 失败: {}", e.toString());
        }
        circuitBreaker.report(healthy, kafkaLag, pending, reason);
    }

    private long pendingStreamMessages(long threshold) {
        List<SeckillOrderRepository.ActivityProductRef> refs = seckillOrderRepository.listActivityProductRefs();
        if (refs == null || refs.isEmpty()) {
            return 0L;
        }
        StreamOperations<String, String, String> ops = stringRedisTemplate.opsForStream();
        long total = 0;
        int limit = (int) Math.max(1, Math.min(Integer.MAX_VALUE, threshold + 1));
        for (SeckillOrderRepository.ActivityProductRef ref : refs) {
            String streamKey = SeckillRedisKeys.stream(ref.activityId(), ref.productId());
            try {
                PendingMessages pending = ops.pending(streamKey, relayGroup, Range.unbounded(), limit);
                if (pending != null) {
                    total += pending.size();
                }
            } catch (RuntimeException e) {
                // 新活动尚未创建 relay 消费组（NOGROUP）不算 Redis 故障
                String msg = e.getMessage();
                if (msg == null || !msg.contains("NOGROUP")) {
                    throw e;
                }
            }
            if (total > threshold) {
                break;
            }
        }
        return total;
    }
}
