package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Outbox.OutboxRepository;
import com.chx.saleswithagent.Repository.FailureEventRepository;
import com.chx.saleswithagent.Service.SeckillCircuitBreaker;
import com.chx.saleswithagent.Service.SeckillMetrics;
import com.chx.saleswithagent.Service.SeckillMonitorService;
import com.chx.saleswithagent.VO.SeckillAlertItemVO;
import com.chx.saleswithagent.VO.SeckillMonitorOverviewVO;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 秒杀监控概览：DB 瞬时计数 + Micrometer 计数器累计值 + 告警规则。
 *
 * 告警规则（面板/定时任务共用）：
 * - 有 OPEN 对账差异 / 被冻结活动；
 * - 有超时仍未关闭的待支付订单（可能超时关单任务异常）；
 * - Outbox 待投递积压 > 100；
 * - 存在 failed/dlq 类计数器非零（中继/清扫/Outbox 投递失败过）。
 */
@Service
@Slf4j
public class SeckillMonitorServiceImpl implements SeckillMonitorService {

    private static final long OUTBOX_BACKLOG_ALERT_THRESHOLD = 100L;

    @Resource
    private SeckillMetrics seckillMetrics;

    @Resource
    private MeterRegistry meterRegistry;

    @Resource
    private OutboxRepository outboxRepository;

    @Resource
    private FailureEventRepository failureEventRepository;

    @Resource
    private SeckillCircuitBreaker seckillCircuitBreaker;

    @Override
    public SeckillMonitorOverviewVO overview() {
        SeckillMonitorOverviewVO vo = new SeckillMonitorOverviewVO();
        vo.setGeneratedAt(LocalDateTime.now());
        vo.setActiveActivities(seckillMetrics.activeActivities());
        vo.setFrozenActivities(seckillMetrics.frozenActivities());
        vo.setPendingPaymentOrders(seckillMetrics.pendingPaymentOrders());
        vo.setExpiredPendingOrders(seckillMetrics.expiredPendingOrders());
        vo.setOpenReconcileDiffs(seckillMetrics.openReconcileDiffs());
        long outboxBacklog;
        try {
            outboxBacklog = outboxRepository.countPending();
        } catch (Exception e) {
            outboxBacklog = -1L;
        }
        vo.setOutboxBacklog(outboxBacklog);
        long openFailures;
        try {
            openFailures = failureEventRepository.countOpen();
        } catch (Exception e) {
            openFailures = -1L;
        }
        vo.setOpenFailures(openFailures);
        SeckillCircuitBreaker.Snapshot circuit = seckillCircuitBreaker.snapshot();
        vo.setSeckillCircuitOpen(circuit.open());
        vo.setSeckillCircuitReason(circuit.reason());
        vo.setSeckillCircuitKafkaLag(circuit.kafkaLag());
        vo.setSeckillCircuitStreamPending(circuit.streamPending());

        Map<String, Double> counters = new TreeMap<>();
        for (Meter meter : meterRegistry.getMeters()) {
            if (!(meter instanceof Counter counter)) {
                continue;
            }
            String name = meter.getId().getName();
            if (name.startsWith("seckill.") || name.startsWith("outbox.")) {
                counters.merge(name, counter.count(), Double::sum);
            }
        }
        vo.setCounters(counters);

        List<String> alerts = new ArrayList<>();
        List<SeckillAlertItemVO> alertItems = new ArrayList<>();
        if (vo.getOpenReconcileDiffs() > 0) {
            String message = "存在 " + vo.getOpenReconcileDiffs() + " 条未处理的对账差异";
            alerts.add(message);
            alertItems.add(alertItem("reconcile_open", "RECONCILE", "CRITICAL", message,
                    vo.getOpenReconcileDiffs(), 0));
        }
        if (vo.getFrozenActivities() > 0) {
            String message = "存在 " + vo.getFrozenActivities() + " 个被冻结的秒杀活动";
            alerts.add(message);
            alertItems.add(alertItem("activity_frozen", "ACTIVITY_FROZEN", "WARNING", message,
                    vo.getFrozenActivities(), 0));
        }
        if (vo.getExpiredPendingOrders() > 0) {
            String message = "存在 " + vo.getExpiredPendingOrders() + " 笔超时未关闭的待支付秒杀订单";
            alerts.add(message);
            alertItems.add(alertItem("expired_pending_orders", "ORDER_TIMEOUT", "CRITICAL", message,
                    vo.getExpiredPendingOrders(), 0));
        }
        if (vo.getOutboxBacklog() > OUTBOX_BACKLOG_ALERT_THRESHOLD) {
            String message = "Outbox 待投递积压 " + vo.getOutboxBacklog() + " 超过阈值 "
                    + OUTBOX_BACKLOG_ALERT_THRESHOLD;
            alerts.add(message);
            alertItems.add(alertItem("outbox_backlog", "OUTBOX_BACKLOG", "WARNING", message,
                    vo.getOutboxBacklog(), OUTBOX_BACKLOG_ALERT_THRESHOLD));
        }
        if (vo.isSeckillCircuitOpen()) {
            String message = "秒杀受理动态熔断已打开：" + vo.getSeckillCircuitReason();
            alerts.add(message);
            alertItems.add(alertItem("seckill_circuit_open", "CIRCUIT_OPEN", "WARNING", message,
                    vo.getSeckillCircuitKafkaLag(), 0));
        }
        if (vo.getOpenFailures() > 0) {
            String message = "存在 " + vo.getOpenFailures() + " 条未闭环的失败事件（Outbox FAILED / Kafka DLT）";
            alerts.add(message);
            alertItems.add(alertItem("dead_letter_open", "DEAD_LETTER", "CRITICAL", message,
                    vo.getOpenFailures(), 0));
        }
        for (Map.Entry<String, Double> entry : counters.entrySet()) {
            String name = entry.getKey();
            if ((name.contains("failed") || name.contains("dlq"))
                    && entry.getValue() != null && entry.getValue() > 0) {
                String message = "计数器 " + name + " 非零（" + entry.getValue() + "），请检查失败日志/DLT";
                alerts.add(message);
                String keySuffix = name.length() > 110 ? name.substring(0, 110) : name;
                alertItems.add(alertItem("counter_failed:" + keySuffix, "COUNTER_FAILED", "CRITICAL",
                        message, entry.getValue(), 0));
            }
        }
        vo.setAlerts(alerts);
        vo.setAlertItems(alertItems);
        return vo;
    }

    private SeckillAlertItemVO alertItem(String key, String type, String severity,
                                         String message, double metricValue, double thresholdValue) {
        SeckillAlertItemVO item = new SeckillAlertItemVO();
        item.setAlertKey(key);
        item.setAlertType(type);
        item.setSeverity(severity);
        item.setMessage(message);
        item.setMetricValue(BigDecimal.valueOf(metricValue).setScale(2, RoundingMode.HALF_UP));
        item.setThresholdValue(BigDecimal.valueOf(thresholdValue).setScale(2, RoundingMode.HALF_UP));
        return item;
    }
}
