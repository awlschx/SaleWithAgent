package com.chx.saleswithagent.Service;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 秒杀业务指标快照：供 Micrometer 指标、监控概览和告警判断共用。
 *
 * 查询失败返回 -1，避免监控本身故障拖垮业务；DB 计数是瞬时值，
 * 低频查询（告警任务默认 30s、面板按需）可接受。
 */
@Component
public class SeckillMetrics {

    private final JdbcTemplate jdbc;

    public SeckillMetrics(JdbcTemplate jdbc, MeterRegistry meterRegistry) {
        this.jdbc = jdbc;
        Gauge.builder("seckill.activities.active", this, SeckillMetrics::activeActivities)
                .description("当前未结束的秒杀活动数").register(meterRegistry);
        Gauge.builder("seckill.activities.frozen", this, SeckillMetrics::frozenActivities)
                .description("当前被冻结的未结束秒杀活动数").register(meterRegistry);
        Gauge.builder("seckill.orders.pending_payment", this, SeckillMetrics::pendingPaymentOrders)
                .description("待支付秒杀订单数").register(meterRegistry);
        Gauge.builder("seckill.orders.expired_pending", this, SeckillMetrics::expiredPendingOrders)
                .description("已超过支付截止时间仍待支付的秒杀订单数").register(meterRegistry);
        Gauge.builder("seckill.reconcile.open_diffs", this, SeckillMetrics::openReconcileDiffs)
                .description("未处理的对账差异数").register(meterRegistry);
    }

    public long activeActivities() {
        return queryLong("SELECT COUNT(*) FROM seckill_activity WHERE status <> 2 AND end_at > NOW()");
    }

    public long frozenActivities() {
        return queryLong("SELECT COUNT(*) FROM seckill_activity " +
                "WHERE status <> 2 AND end_at > NOW() AND frozen = 1");
    }

    public long pendingPaymentOrders() {
        return queryLong("SELECT COUNT(*) FROM orders WHERE order_type = 1 AND status = '待支付'");
    }

    public long expiredPendingOrders() {
        return queryLong("SELECT COUNT(*) FROM orders WHERE order_type = 1 AND status = '待支付' " +
                "AND pay_expire_at IS NOT NULL AND pay_expire_at <= NOW()");
    }

    public long openReconcileDiffs() {
        return queryLong("SELECT COUNT(*) FROM seckill_reconcile_diff WHERE status = 'OPEN'");
    }

    private long queryLong(String sql) {
        try {
            Long value = jdbc.queryForObject(sql, Long.class);
            return value == null ? -1L : value;
        } catch (Exception e) {
            return -1L;
        }
    }
}
