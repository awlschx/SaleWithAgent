package com.chx.saleswithagent.Scheduler;

import com.chx.saleswithagent.Repository.SeckillAdminRepository;
import com.chx.saleswithagent.Repository.SeckillReconcileRepository;
import com.chx.saleswithagent.Service.SeckillAdminService;
import com.chx.saleswithagent.Service.SeckillReconcileService;
import com.chx.saleswithagent.Service.SeckillStuckCleanupService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 秒杀运维任务：
 * 1. 卡住资格清扫（默认 30s 一轮，受理超过 60s 仍在途的资格）；
 * 2. 对账（默认 60s 一轮，不一致时写差异并冻结活动）。
 *
 * 调度只负责发现/循环，事务边界在 SeckillReleaseService / SeckillReconcileService 内；
 * 单条失败不影响同批其他活动，下一轮继续。
 */
@Component
@Slf4j
public class SeckillMaintenanceScheduler {

    @Resource
    private SeckillStuckCleanupService seckillStuckCleanupService;

    @Resource
    private SeckillReconcileService seckillReconcileService;

    @Resource
    private SeckillReconcileRepository seckillReconcileRepository;

    @Resource
    private SeckillAdminService seckillAdminService;

    @Resource
    private SeckillAdminRepository seckillAdminRepository;

    @Value("${app.seckill.stuck-after-ms:60000}")
    private long stuckAfterMs;

    @Value("${app.seckill.stuck-batch-size:100}")
    private int stuckBatchSize;

    @Value("${app.seckill.reconcile-batch-size:50}")
    private int reconcileBatchSize;

    /** 活动开始：status 0→1 + Redis state.status 同步 */
    @Scheduled(fixedDelayString = "${app.seckill.activity-start-scan-ms:1000}",
            initialDelayString = "${app.seckill.release-initial-delay-ms:3000}")
    public void activateDueActivities() {
        List<Long> activityIds;
        try {
            activityIds = seckillAdminRepository.findStartDueActivityIds(reconcileBatchSize);
        } catch (Exception e) {
            log.error("秒杀到点活动扫描失败", e);
            return;
        }
        for (Long activityId : activityIds) {
            try {
                seckillAdminService.activateDueActivity(activityId);
            } catch (Exception e) {
                log.error("秒杀活动开始状态同步失败 activityId={}", activityId, e);
            }
        }
    }

    @Scheduled(fixedDelayString = "${app.seckill.stuck-scan-ms:30000}",
            initialDelayString = "${app.seckill.maintenance-initial-delay-ms:15000}")
    public void cleanupStuckQualifications() {
        try {
            int handled = seckillStuckCleanupService.cleanupStuck(stuckAfterMs, stuckBatchSize);
            if (handled > 0) {
                log.info("秒杀卡住清扫完成 handled={}", handled);
            }
        } catch (Exception e) {
            log.error("秒杀卡住清扫任务失败", e);
        }
    }

    @Scheduled(fixedDelayString = "${app.seckill.reconcile-scan-ms:60000}",
            initialDelayString = "${app.seckill.maintenance-initial-delay-ms:15000}")
    public void reconcileActivities() {
        List<Long> activityIds;
        try {
            activityIds = seckillReconcileRepository.findReconcileActivityIds(reconcileBatchSize);
        } catch (Exception e) {
            log.error("秒杀对账活动扫描失败", e);
            return;
        }
        for (Long activityId : activityIds) {
            try {
                seckillReconcileService.reconcileActivity(activityId);
            } catch (Exception e) {
                log.error("秒杀活动对账失败 activityId={}", activityId, e);
            }
        }
    }
}
