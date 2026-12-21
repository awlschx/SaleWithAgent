package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.DTO.SeckillQualifiedEvent;
import com.chx.saleswithagent.Mq.SeckillKafkaLagInspector;
import com.chx.saleswithagent.Repository.OrdersRepository;
import com.chx.saleswithagent.Repository.SeckillOrderRepository;
import com.chx.saleswithagent.Repository.SeckillRedisRepository;
import com.chx.saleswithagent.Repository.SeckillReleaseRepository;
import com.chx.saleswithagent.Service.SeckillReleaseService;
import com.chx.saleswithagent.Service.SeckillStuckCleanupService;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 卡住资格清扫实现。
 *
 * “确认不在途”规则：
 * 1. kafka 模式：Redis Stream relay 待确认列表里没有该 qualificationId，且 Kafka 消费组
 *    所有分区 lag 总和为 0；无法读取消费组进度或存在 lag 时整轮保守跳过；
 * 2. in-process 模式：没有 Kafka 中继/消费者，超过阈值后直接按系统失败释放。
 *
 * 已有 DB 终态的资格不调用释放服务，只修复 Redis 投影（markOrdered/clearSlot），避免误释放。
 */
@Service
@Slf4j
public class SeckillStuckCleanupServiceImpl implements SeckillStuckCleanupService {

    private static final int QUALIFICATION_ORDERED = 1;
    private static final int QUALIFICATION_FAILED = 2;
    private static final int QUALIFICATION_RELEASED = 3;
    private static final int QUALIFICATION_REFUNDED = 4;

    @Resource
    private SeckillOrderRepository seckillOrderRepository;

    @Resource
    private SeckillReleaseRepository seckillReleaseRepository;

    @Resource
    private SeckillRedisRepository seckillRedisRepository;

    @Resource
    private OrdersRepository ordersRepository;

    @Resource
    private SeckillReleaseService seckillReleaseService;

    /** 仅 kafka 模式装配；in-process 模式为 null */
    @Autowired(required = false)
    private SeckillKafkaLagInspector kafkaLagInspector;

    @Resource
    private MeterRegistry meterRegistry;

    @Value("${app.outbox.mode:in-process}")
    private String outboxMode;

    @Value("${app.seckill.relay-group:relay}")
    private String relayGroup;

    @Value("${app.seckill.stuck-pending-scan-limit:500}")
    private int pendingScanLimit;

    @Override
    public int cleanupStuck(long thresholdMs, int batchSize) {
        List<SeckillOrderRepository.ActivityProductRef> refs = seckillOrderRepository.listActivityProductRefs();
        if (refs.isEmpty()) {
            return 0;
        }
        boolean kafkaMode = "kafka".equalsIgnoreCase(outboxMode);
        if (kafkaMode) {
            SeckillKafkaLagInspector inspector = kafkaLagInspector;
            if (inspector == null) {
                log.warn("秒杀卡住清扫跳过：kafka 模式但缺少消费进度检查器");
                return 0;
            }
            try {
                long lag = inspector.consumerLag();
                if (lag > 0) {
                    log.debug("秒杀卡住清扫跳过：Kafka 消费组仍有 lag={}", lag);
                    return 0;
                }
            } catch (Exception e) {
                log.warn("秒杀卡住清扫跳过：无法确认 Kafka 消费进度 {}", e.toString());
                return 0;
            }
        }

        long cutoffMs = System.currentTimeMillis() - Math.max(1000L, thresholdMs);
        int handled = 0;
        for (SeckillOrderRepository.ActivityProductRef ref : refs) {
            long activityId = ref.activityId();
            long productId = ref.productId();
            try {
                List<String> candidates = seckillRedisRepository.listStuckInflight(
                        activityId, productId, cutoffMs, batchSize);
                if (candidates.isEmpty()) {
                    continue;
                }
                SeckillRedisRepository.PendingScan pendingScan = null;
                if (kafkaMode) {
                    pendingScan = seckillRedisRepository.scanPendingQualifications(
                            activityId, productId, relayGroup, pendingScanLimit);
                    if (!pendingScan.complete()) {
                        log.warn("秒杀卡住清扫跳过：Stream pending 无法完整确认 activityId={} productId={}",
                                activityId, productId);
                        meterRegistry.counter("seckill.stuck.skipped").increment();
                        continue;
                    }
                }
                for (String qualificationId : candidates) {
                    try {
                        if (handleCandidate(activityId, productId, qualificationId, pendingScan, kafkaMode)) {
                            handled++;
                        }
                    } catch (Exception e) {
                        meterRegistry.counter("seckill.stuck.failed").increment();
                        log.error("秒杀卡住资格处理失败 activityId={} productId={} qualificationId={}",
                                activityId, productId, qualificationId, e);
                    }
                }
            } catch (Exception e) {
                log.warn("秒杀卡住清扫读取失败 activityId={} productId={}", activityId, productId, e);
            }
        }
        if (handled > 0) {
            log.info("秒杀卡住清扫本轮处理 {} 条", handled);
        }
        return handled;
    }

    private boolean handleCandidate(long activityId,
                                    long productId,
                                    String qualificationId,
                                    SeckillRedisRepository.PendingScan pendingScan,
                                    boolean kafkaMode) {
        String userIdRaw = seckillRedisRepository.getInflightUserId(activityId, productId, qualificationId);
        if (userIdRaw == null || userIdRaw.isBlank()) {
            meterRegistry.counter("seckill.stuck.skipped").increment();
            log.warn("秒杀卡住清扫跳过：缺少 inflight 元数据 activityId={} productId={} qualificationId={}",
                    activityId, productId, qualificationId);
            return false;
        }
        long userId;
        try {
            userId = Long.parseLong(userIdRaw.trim());
        } catch (NumberFormatException e) {
            meterRegistry.counter("seckill.stuck.skipped").increment();
            log.warn("秒杀卡住清扫跳过：inflight userId 非法 qualificationId={} userId={}",
                    qualificationId, userIdRaw);
            return false;
        }

        // 1) DB 已有终态资格：只修投影，不重复释放
        SeckillReleaseRepository.QualificationRow qualification =
                seckillReleaseRepository.findQualification(qualificationId);
        if (qualification != null) {
            if (qualification.status() == QUALIFICATION_ORDERED && qualification.orderNo() != null) {
                seckillRedisRepository.markOrdered(activityId, productId, qualification.userId(),
                        qualificationId, qualification.orderNo());
                meterRegistry.counter("seckill.stuck.projection_fixed").increment();
                log.info("秒杀卡住清扫修复槽位投影：资格已成单 qualificationId={} orderNo={}",
                        qualificationId, qualification.orderNo());
                return true;
            }
            if (qualification.status() == QUALIFICATION_FAILED
                    || qualification.status() == QUALIFICATION_RELEASED) {
                seckillRedisRepository.clearSlot(activityId, productId, qualification.userId(),
                        qualificationId, qualification.orderNo() == null ? "" : qualification.orderNo());
                meterRegistry.counter("seckill.stuck.projection_fixed").increment();
                log.info("秒杀卡住清扫清理终态资格投影 qualificationId={} status={}",
                        qualificationId, qualification.status());
                return true;
            }
            if (qualification.status() == QUALIFICATION_REFUNDED) {
                // 已退款资格不恢复购买资格：槽位修复为 R|orderNo，并清在途登记（退款 afterCommit 投影失败时兜底）
                if (qualification.orderNo() != null) {
                    seckillRedisRepository.markRefunded(activityId, productId, qualification.userId(),
                            qualificationId, qualification.orderNo());
                } else {
                    seckillRedisRepository.clearSlot(activityId, productId, qualification.userId(),
                            qualificationId, "");
                }
                meterRegistry.counter("seckill.stuck.projection_fixed").increment();
                log.info("秒杀卡住清扫修复已退款资格槽位投影 qualificationId={}", qualificationId);
                return true;
            }
            meterRegistry.counter("seckill.stuck.skipped").increment();
            log.warn("秒杀卡住清扫跳过：资格状态不是终态 qualificationId={} status={}",
                    qualificationId, qualification.status());
            return false;
        }

        // 2) 资格不存在但订单存在（异常/并发窗口）：按已成单修投影
        String existingOrderNo = ordersRepository.findOrderNoBySeckillQualificationId(qualificationId);
        if (existingOrderNo != null) {
            seckillRedisRepository.markOrdered(activityId, productId, userId, qualificationId, existingOrderNo);
            meterRegistry.counter("seckill.stuck.projection_fixed").increment();
            log.info("秒杀卡住清扫修复槽位投影：订单已存在 qualificationId={} orderNo={}",
                    qualificationId, existingOrderNo);
            return true;
        }

        // 3) 无订单、无资格：释放前再次确认 Kafka lag 为 0，且不在 relay pending
        if (kafkaMode) {
            if (kafkaLagInspector == null) {
                meterRegistry.counter("seckill.stuck.skipped").increment();
                return false;
            }
            try {
                if (kafkaLagInspector.consumerLag() != 0L) {
                    meterRegistry.counter("seckill.stuck.skipped").increment();
                    log.debug("秒杀卡住清扫跳过：释放前 Kafka 出现 lag qualificationId={}", qualificationId);
                    return false;
                }
            } catch (Exception e) {
                meterRegistry.counter("seckill.stuck.skipped").increment();
                log.warn("秒杀卡住清扫跳过：释放前无法确认 Kafka lag qualificationId={} error={}",
                        qualificationId, e.toString());
                return false;
            }
            if (pendingScan != null && pendingScan.qualificationIds().contains(qualificationId)) {
                meterRegistry.counter("seckill.stuck.skipped").increment();
                log.debug("秒杀卡住清扫跳过：仍在 Stream relay pending qualificationId={}", qualificationId);
                return false;
            }
        }

        SeckillQualifiedEvent event = new SeckillQualifiedEvent();
        event.setQualificationId(qualificationId);
        event.setActivityId(activityId);
        event.setProductId(productId);
        event.setUserId(userId);
        seckillReleaseService.releaseQualifiedWithoutOrder(event, "SYSTEM_BUSY");
        meterRegistry.counter("seckill.stuck.cleaned").increment();
        log.warn("秒杀卡住资格已按 SYSTEM_BUSY 释放 activityId={} productId={} qualificationId={} userId={}",
                activityId, productId, qualificationId, userId);
        return true;
    }
}
