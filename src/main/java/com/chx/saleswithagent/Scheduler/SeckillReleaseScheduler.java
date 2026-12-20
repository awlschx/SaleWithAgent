package com.chx.saleswithagent.Scheduler;

import com.chx.saleswithagent.Repository.SeckillReleaseRepository;
import com.chx.saleswithagent.Service.SeckillReleaseService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 秒杀统一释放任务：
 * 1. 15 分钟支付超时关单；
 * 2. 到达 end_at 的活动结束回收活动池并关闭待支付订单。
 *
 * 多实例部署时各实例可能同时扫到同一批数据：真正的幂等由
 * seckill_activity/orders/seckill_qualification 状态 CAS + seckill_stock_ledger.idem_key 唯一键保证；
 * 每个订单/活动单独事务，单个失败不影响同批其他项（下一轮继续重试）。
 */
@Component
@Slf4j
public class SeckillReleaseScheduler {

    @Resource
    private SeckillReleaseRepository seckillReleaseRepository;

    @Resource
    private SeckillReleaseService seckillReleaseService;

    @Value("${app.seckill.release-batch-size:100}")
    private int batchSize;

    /** 15 分钟支付超时扫描 */
    @Scheduled(fixedDelayString = "${app.seckill.timeout-scan-ms:10000}",
            initialDelayString = "${app.seckill.release-initial-delay-ms:3000}")
    public void closeTimeoutOrders() {
        List<String> orderNos;
        try {
            orderNos = seckillReleaseRepository.findTimeoutOrderNos(batchSize);
        } catch (Exception e) {
            log.error("秒杀超时订单扫描失败", e);
            return;
        }
        for (String orderNo : orderNos) {
            try {
                seckillReleaseService.closeTimeoutOrder(orderNo);
            } catch (Exception e) {
                log.error("秒杀超时订单释放失败 orderNo={}", orderNo, e);
            }
        }
    }

    /** 活动结束扫描（按 end_at 时间立即触发） */
    @Scheduled(fixedDelayString = "${app.seckill.activity-end-scan-ms:1000}",
            initialDelayString = "${app.seckill.release-initial-delay-ms:3000}")
    public void endDueActivities() {
        List<Long> activityIds;
        try {
            activityIds = seckillReleaseRepository.findDueActivityIds(batchSize);
        } catch (Exception e) {
            log.error("秒杀到期活动扫描失败", e);
            return;
        }
        for (Long activityId : activityIds) {
            try {
                seckillReleaseService.endActivity(activityId);
            } catch (Exception e) {
                log.error("秒杀活动结束释放失败 activityId={}", activityId, e);
            }
        }
    }
}
