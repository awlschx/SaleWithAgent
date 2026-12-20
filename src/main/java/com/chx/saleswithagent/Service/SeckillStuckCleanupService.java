package com.chx.saleswithagent.Service;

/**
 * 卡住资格清扫服务。
 *
 * 对 Redis inflight 中超过阈值仍未落终态的资格：
 * - DB 已有订单/终态资格 → 只修复 Redis 投影（markOrdered / clearSlot）；
 * - DB 无订单无资格 → 在确认不在 relay pending 且 Kafka 消费组无 lag 后，
 *   判 SYSTEM_BUSY 并走统一释放（活动进行中回池，已结束退商品库存）。
 */
public interface SeckillStuckCleanupService {

    /**
     * @param thresholdMs 受理时间早于 now-thresholdMs 的 inflight 才算卡住
     * @param batchSize   每个活动商品每轮最多处理数量
     * @return 本轮修复/释放的资格数量
     */
    int cleanupStuck(long thresholdMs, int batchSize);
}
