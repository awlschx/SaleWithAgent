package com.chx.saleswithagent.Scheduler;

import com.chx.saleswithagent.Service.SeckillMonitorService;
import com.chx.saleswithagent.VO.SeckillMonitorOverviewVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Set;

/**
 * 秒杀告警巡检：定期读取监控概览，状态变化时输出 WARN/INFO 日志。
 *
 * 外部告警渠道（钉钉/企业微信/Prometheus Alertmanager）可在 logback appender 或
 * SeckillMonitorService.overview() 的 alerts 基础上继续接入；当前不依赖外部服务。
 */
@Component
@Slf4j
public class SeckillAlertScheduler {

    @Resource
    private SeckillMonitorService seckillMonitorService;

    private Set<String> lastAlerts = Set.of();

    @Scheduled(fixedDelayString = "${app.seckill.alert-scan-ms:30000}",
            initialDelayString = "${app.seckill.maintenance-initial-delay-ms:15000}")
    public void checkAlerts() {
        try {
            SeckillMonitorOverviewVO overview = seckillMonitorService.overview();
            Set<String> current = new HashSet<>(overview.getAlerts());
            if (current.equals(lastAlerts)) {
                return;
            }
            if (current.isEmpty()) {
                log.info("秒杀告警已全部解除");
            } else {
                log.warn("秒杀告警触发：{}", overview.getAlerts());
            }
            lastAlerts = current;
        } catch (Exception e) {
            log.error("秒杀告警巡检失败", e);
        }
    }
}
