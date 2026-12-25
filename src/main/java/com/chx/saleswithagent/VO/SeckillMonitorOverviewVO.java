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
    /** 未关闭的失败事件（Outbox FAILED / Kafka DLT）数量；-1 表示读取失败 */
    private long openFailures;
    /** 秒杀新受理动态熔断状态与最近探测值 */
    private boolean seckillCircuitOpen;
    private String seckillCircuitReason;
    private long seckillCircuitKafkaLag;
    private long seckillCircuitStreamPending;
    /** 当前进程内所有 seckill./outbox. 计数器累计值（name -> count） */
    private Map<String, Double> counters;
    /** 当前触发的告警文案（兼容旧前端/飞书摘要） */
    private List<String> alerts;
    /** 当前触发的告警结构（稳定 key + 指标值），用于历史落库/确认/静默 */
    private List<SeckillAlertItemVO> alertItems;
}
