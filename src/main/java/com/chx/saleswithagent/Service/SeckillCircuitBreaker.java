package com.chx.saleswithagent.Service;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 秒杀受理动态熔断器。
 *
 * <p>只控制新的 HTTP 秒杀提交入口，不修改已进入 Redis Stream/Kafka 的在途资格：
 * Kafka 不可用、消费 lag 超阈值、Redis Stream 待处理超阈值时打开；连续恢复健康后关闭。
 * 采用失败阈值 + 冷却期 + 恢复成功次数滞回，避免抖动。
 */
@Component
@Slf4j
public class SeckillCircuitBreaker {

    public record Snapshot(boolean open, String reason, long kafkaLag, long streamPending,
                           boolean kafkaHealthy, long lastCheckedAtMs, long openedAtMs,
                           int consecutiveFailures, int consecutiveSuccesses) {
    }

    @Value("${app.seckill.circuit.enabled:true}")
    private boolean enabled = true;
    @Value("${app.seckill.circuit.failure-threshold:2}")
    private int failureThreshold = 2;
    @Value("${app.seckill.circuit.recovery-successes:2}")
    private int recoverySuccesses = 2;
    @Value("${app.seckill.circuit.cooldown-seconds:15}")
    private long cooldownSeconds = 15;
    @Value("${app.seckill.circuit.kafka-lag-threshold:1000}")
    private long kafkaLagThreshold = 1000;
    @Value("${app.seckill.circuit.stream-pending-threshold:500}")
    private long streamPendingThreshold = 500;

    @Resource
    private MeterRegistry meterRegistry;

    private volatile boolean open;
    private volatile String reason = "";
    private volatile long kafkaLag = -1;
    private volatile long streamPending = -1;
    private volatile boolean kafkaHealthy = true;
    private volatile long lastCheckedAtMs;
    private volatile long openedAtMs;
    private volatile int consecutiveFailures;
    private volatile int consecutiveSuccesses;

    @PostConstruct
    void registerMetrics() {
        if (meterRegistry == null) {
            return;
        }
        Gauge.builder("seckill.circuit.open", this, b -> b.isOpen() ? 1d : 0d)
                .description("秒杀受理熔断是否打开（1=打开）").register(meterRegistry);
        Gauge.builder("seckill.circuit.kafka_lag", this, b -> b.kafkaLag)
                .description("最近一次观测到的秒杀 Kafka 消费 lag").register(meterRegistry);
        Gauge.builder("seckill.circuit.stream_pending", this, b -> b.streamPending)
                .description("最近一次观测到的秒杀 Redis Stream 待处理消息数").register(meterRegistry);
    }

    /**
     * 上报一次健康探测结果（调度器调用；也供故障注入单测直接调用）。
     *
     * @param healthy Kafka 与 Redis 都健康且积压未超阈值
     * @param kafkaLag 当前 Kafka 消费 lag，无法读取传 -1
     * @param pending 当前 Redis Stream 待处理数，无法读取传 -1
     * @param failureReason 不健康原因
     */
    public synchronized void report(boolean healthy, long kafkaLag, long pending, String failureReason) {
        this.lastCheckedAtMs = System.currentTimeMillis();
        this.kafkaLag = kafkaLag;
        this.streamPending = pending;
        this.kafkaHealthy = healthy;
        if (!enabled) {
            this.open = false;
            this.reason = "";
            this.consecutiveFailures = 0;
            this.consecutiveSuccesses = 0;
            return;
        }
        if (!healthy) {
            this.consecutiveSuccesses = 0;
            this.consecutiveFailures++;
            this.reason = failureReason == null || failureReason.isBlank() ? "health check failed" : failureReason;
            if (!this.open && this.consecutiveFailures >= Math.max(1, failureThreshold)) {
                this.open = true;
                this.openedAtMs = System.currentTimeMillis();
                log.error("秒杀受理熔断打开 reason={} kafkaLag={} streamPending={}",
                        this.reason, kafkaLag, pending);
            }
            return;
        }
        this.consecutiveFailures = 0;
        if (!this.open) {
            this.consecutiveSuccesses = 0;
            return;
        }
        long cooldownMs = Math.max(0, cooldownSeconds) * 1000L;
        if (System.currentTimeMillis() - openedAtMs < cooldownMs) {
            this.consecutiveSuccesses = 0;
            return;
        }
        this.consecutiveSuccesses++;
        if (this.consecutiveSuccesses >= Math.max(1, recoverySuccesses)) {
            this.open = false;
            this.reason = "";
            this.consecutiveSuccesses = 0;
            log.info("秒杀受理熔断恢复 kafkaLag={} streamPending={}", kafkaLag, pending);
        }
    }

    public boolean isOpen() {
        return enabled && open;
    }

    public boolean allowsAdmission() {
        return !isOpen();
    }

    public Snapshot snapshot() {
        return new Snapshot(open, reason, kafkaLag, streamPending, kafkaHealthy,
                lastCheckedAtMs, openedAtMs, consecutiveFailures, consecutiveSuccesses);
    }

    public long lagThreshold() {
        return kafkaLagThreshold;
    }

    public long streamPendingThreshold() {
        return streamPendingThreshold;
    }

    public boolean enabled() {
        return enabled;
    }

    // 测试辅助：直接断言/注入阈值，不依赖 Spring @Value
    public void configureForTest(boolean enabled, int failureThreshold, int recoverySuccesses,
                                 long cooldownSeconds, long kafkaLagThreshold, long streamPendingThreshold) {
        this.enabled = enabled;
        this.failureThreshold = failureThreshold;
        this.recoverySuccesses = recoverySuccesses;
        this.cooldownSeconds = cooldownSeconds;
        this.kafkaLagThreshold = kafkaLagThreshold;
        this.streamPendingThreshold = streamPendingThreshold;
    }
}
