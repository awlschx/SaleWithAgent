package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 秒杀指标告警面板数据 */
@Data
public class SeckillMonitorOverviewVO {

    private LocalDateTime generatedAt;
    private long activeActivities;
    private long frozenActivities;
    private long pendingPaymentOrders;
    private long expiredPendingOrders;
    private long openReconcileDiffs;
    private long outboxBacklog;
    /** 当前进程内所有 seckill./outbox. 计数器累计值（name -> count） */
    private Map<String, Double> counters;
    /** 当前触发的告警文案 */
    private List<String> alerts;
}
