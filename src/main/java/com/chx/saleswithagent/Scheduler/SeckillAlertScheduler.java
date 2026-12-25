package com.chx.saleswithagent.Scheduler;

import com.chx.saleswithagent.Service.FeishuAlertNotifier;
import com.chx.saleswithagent.Service.SeckillAlertService;
import com.chx.saleswithagent.Service.SeckillMonitorService;
import com.chx.saleswithagent.VO.SeckillAlertVO;
import com.chx.saleswithagent.VO.SeckillMonitorOverviewVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 秒杀告警巡检：读取监控概览 -> 同步告警历史（OPEN/RESOLVED）-> 对未确认/未静默且到提醒周期的告警发飞书。
 *
 * - 同一告警稳定 key：首次触发立即发一次；之后按 reminder-minutes 重复提醒；
 * - 管理员确认或静默后停止提醒，但告警仍保持 OPEN 直到指标恢复；
 * - 恢复时仅对“此前通知过”的事件发送恢复通知；
 * - 监控指标读取失败（-1）时跳过同步，避免 DB 故障时把 OPEN 告警误判为已恢复。
 */
@Component
@Slf4j
@ConditionalOnProperty(name = "app.seckill.alert-scheduler-enabled", havingValue = "true", matchIfMissing = true)
public class SeckillAlertScheduler {

    @Resource
    private SeckillMonitorService seckillMonitorService;

    @Resource
    private SeckillAlertService seckillAlertService;

    @Resource
    private FeishuAlertNotifier feishuAlertNotifier;

    @Value("${app.alert.reminder-minutes:15}")
    private int reminderMinutes;

    @Scheduled(fixedDelayString = "${app.seckill.alert-scan-ms:30000}",
            initialDelayString = "${app.seckill.maintenance-initial-delay-ms:15000}")
    public void checkAlerts() {
        try {
            SeckillMonitorOverviewVO overview = seckillMonitorService.overview();
            if (!metricsTrusted(overview)) {
                log.warn("秒杀监控指标读取不完整，跳过本轮告警历史同步（避免误恢复）");
                return;
            }
            SeckillAlertService.AlertSyncResult result =
                    seckillAlertService.sync(overview.getAlertItems(), reminderMinutes);

            List<SeckillAlertVO> notifyEvents = result.notifyEvents();
            if (!notifyEvents.isEmpty()) {
                log.warn("秒杀告警需要通知：{}", notifyEvents.stream()
                        .map(SeckillAlertVO::getMessage).collect(Collectors.joining("；")));
                if (feishuAlertNotifier.isConfigured()) {
                    feishuAlertNotifier.notifyAsync("【秒杀告警】" + notifyEvents.stream()
                            .map(item -> "[" + item.getSeverity() + "] " + item.getMessage())
                            .collect(Collectors.joining("；")));
                    seckillAlertService.markNotified(notifyEvents.stream()
                            .map(SeckillAlertVO::getId).toList());
                }
            }

            List<SeckillAlertVO> resolved = result.resolvedNotifiedEvents();
            if (!resolved.isEmpty()) {
                log.info("秒杀告警恢复：{}", resolved.stream()
                        .map(SeckillAlertVO::getAlertKey).collect(Collectors.joining("；")));
                if (feishuAlertNotifier.isConfigured()) {
                    feishuAlertNotifier.notifyAsync("【秒杀告警恢复】" + resolved.stream()
                            .map(SeckillAlertVO::getMessage).collect(Collectors.joining("；")));
                }
            }
        } catch (Exception e) {
            log.error("秒杀告警巡检失败", e);
        }
    }

    private boolean metricsTrusted(SeckillMonitorOverviewVO overview) {
        return overview != null
                && overview.getActiveActivities() >= 0
                && overview.getFrozenActivities() >= 0
                && overview.getPendingPaymentOrders() >= 0
                && overview.getExpiredPendingOrders() >= 0
                && overview.getOpenReconcileDiffs() >= 0
                && overview.getOutboxBacklog() >= 0
                && overview.getOpenFailures() >= 0;
    }
}
