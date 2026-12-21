package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.Common.SeckillRedisKeys;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 秒杀 Redis 脚本仓储。
 *
 * 受理脚本 seckill_accept.lua 把“读活动状态 → 查用户槽位 → 查/扣库存 →
 * 写用户槽位 → ZADD 在途 → XADD Stream”放在一个 Lua 中原子执行；
 * 槽位投影脚本在落单/失败后由消费者通过 afterCommit 回调尽力更新（DB 才是权威）。
 * 管理接口/冻结/库存调整/卡住清扫使用额外的原子脚本与查询方法。
 */
@Repository
public class SeckillRedisRepository {

    /** 用户槽位 TTL：活动结束后的保留时间（1 天） */
    private static final long SLOT_TTL_AFTER_END_MS = 24L * 60 * 60 * 1000;

    /** 释放幂等 marker 的 TTL（7 天）：只用于 Redis 投影防重复 +1，DB 台账才是最终权威 */
    private static final long RELEASE_MARKER_TTL_MS = 7L * 24 * 60 * 60 * 1000;

    private final StringRedisTemplate redis;
    private final DefaultRedisScript<String> acceptScript;
    private final DefaultRedisScript<String> slotOrderedScript;
    private final DefaultRedisScript<String> slotClearScript;
    private final DefaultRedisScript<String> slotRefundedScript;
    private final DefaultRedisScript<String> releasePoolScript;
    private final DefaultRedisScript<String> endDrainScript;
    private final DefaultRedisScript<String> initActivityScript;
    private final DefaultRedisScript<String> setFrozenScript;
    private final DefaultRedisScript<String> setStatusScript;
    private final DefaultRedisScript<String> adjustStockScript;

    public SeckillRedisRepository(StringRedisTemplate redis) {
        this.redis = redis;
        this.acceptScript = loadScript("redis/seckill_accept.lua");
        this.slotOrderedScript = loadScript("redis/seckill_slot_ordered.lua");
        this.slotClearScript = loadScript("redis/seckill_slot_clear.lua");
        this.slotRefundedScript = loadScript("redis/seckill_slot_refunded.lua");
        this.releasePoolScript = loadScript("redis/seckill_release_pool.lua");
        this.endDrainScript = loadScript("redis/seckill_end_drain.lua");
        this.initActivityScript = loadScript("redis/seckill_init_activity.lua");
        this.setFrozenScript = loadScript("redis/seckill_set_frozen.lua");
        this.setStatusScript = loadScript("redis/seckill_set_status.lua");
        this.adjustStockScript = loadScript("redis/seckill_adjust_stock.lua");
    }

    /**
     * 执行受理 Lua 脚本。
     *
     * @return 脚本原始返回：ACCEPTED|qualId|acceptedAtMs / DUPLICATE_CLICK /
     *         EXISTING_SUCCESS|orderNo / SOLD_OUT / NOT_STARTED / ENDED / FROZEN / SYSTEM_BUSY
     */
    public String accept(long activityId,
                         long productId,
                         long userId,
                         String qualificationId,
                         long addressId,
                         String traceId) {
        List<String> keys = List.of(
                SeckillRedisKeys.state(activityId),
                SeckillRedisKeys.stock(activityId, productId),
                SeckillRedisKeys.userSlot(activityId, productId, userId),
                SeckillRedisKeys.stream(activityId, productId),
                SeckillRedisKeys.inflight(activityId, productId),
                SeckillRedisKeys.inflightData(activityId, productId));
        String result = redis.execute(acceptScript, keys,
                qualificationId,
                String.valueOf(userId),
                String.valueOf(activityId),
                String.valueOf(productId),
                String.valueOf(addressId),
                traceId == null ? "" : traceId,
                String.valueOf(SLOT_TTL_AFTER_END_MS));
        return result == null ? "SYSTEM_BUSY" : result;
    }

    /** 落单成功投影：P|<qualId> -> S|<orderNo>，并 ZREM 在途、HDEL 在途元数据 */
    public void markOrdered(long activityId,
                            long productId,
                            long userId,
                            String qualificationId,
                            String orderNo) {
        List<String> keys = List.of(
                SeckillRedisKeys.userSlot(activityId, productId, userId),
                SeckillRedisKeys.inflight(activityId, productId),
                SeckillRedisKeys.inflightData(activityId, productId));
        redis.execute(slotOrderedScript, keys, qualificationId, orderNo);
    }

    /** 终态失败/释放投影：删除匹配的处理中槽位，并 ZREM 在途、HDEL 元数据 */
    public void clearProcessingSlot(long activityId,
                                    long productId,
                                    long userId,
                                    String qualificationId) {
        clearSlot(activityId, productId, userId, qualificationId, "");
    }

    /** 退款投影：已成功/处理中槽位改为 R|orderNo（不可再次购买），并清在途登记/元数据 */
    public void markRefunded(long activityId,
                             long productId,
                             long userId,
                             String qualificationId,
                             String orderNo) {
        List<String> keys = List.of(
                SeckillRedisKeys.userSlot(activityId, productId, userId),
                SeckillRedisKeys.inflight(activityId, productId),
                SeckillRedisKeys.inflightData(activityId, productId));
        redis.execute(slotRefundedScript, keys, qualificationId, orderNo);
    }

    /**
     * 删除属于该资格的槽位：P|qualificationId，或 S|orderNo（orderNo 为空时不匹配成功槽位），
     * 同时 ZREM 在途并清除在途元数据。
     */
    public void clearSlot(long activityId,
                          long productId,
                          long userId,
                          String qualificationId,
                          String orderNo) {
        List<String> keys = List.of(
                SeckillRedisKeys.userSlot(activityId, productId, userId),
                SeckillRedisKeys.inflight(activityId, productId),
                SeckillRedisKeys.inflightData(activityId, productId));
        redis.execute(slotClearScript, keys, qualificationId, orderNo == null ? "" : orderNo);
    }

    /**
     * 活动进行中释放回活动池：
     * 幂等 +1 活动池库存，并清理 P|/S| 槽位、inflight 与元数据。
     *
     * @return OK / ALREADY / ENDED / SYSTEM_BUSY，见 seckill_release_pool.lua
     */
    public String returnToPool(long activityId,
                               long productId,
                               long userId,
                               String qualificationId,
                               String orderNo) {
        List<String> keys = List.of(
                SeckillRedisKeys.state(activityId),
                SeckillRedisKeys.stock(activityId, productId),
                SeckillRedisKeys.userSlot(activityId, productId, userId),
                SeckillRedisKeys.inflight(activityId, productId),
                SeckillRedisKeys.releaseMarker(activityId, productId, qualificationId),
                SeckillRedisKeys.inflightData(activityId, productId));
        String result = redis.execute(releasePoolScript, keys,
                qualificationId,
                orderNo == null ? "" : orderNo,
                String.valueOf(RELEASE_MARKER_TTL_MS));
        return result == null ? "SYSTEM_BUSY" : result;
    }

    /**
     * 活动结束：幂等取走并清零活动池库存，同时把 Redis state.status 置为 2。
     *
     * @return 回收数量（整数字符串），或 SYSTEM_BUSY
     */
    public String drainActivityPool(long activityId, long productId) {
        List<String> keys = List.of(
                SeckillRedisKeys.state(activityId),
                SeckillRedisKeys.stock(activityId, productId),
                SeckillRedisKeys.endReturnMarker(activityId, productId));
        String result = redis.execute(endDrainScript, keys);
        return result == null ? "SYSTEM_BUSY" : result;
    }

    /**
     * 活动创建预热：原子写入 state 与所有活动商品初始可抢库存。
     * stockByProduct 的迭代顺序必须与 keys 的参数顺序一致。
     */
    public String initializeActivity(long activityId,
                                     int status,
                                     int frozen,
                                     long startAtMs,
                                     long endAtMs,
                                     Map<Long, Integer> stockByProduct) {
        List<String> keys = new ArrayList<>();
        keys.add(SeckillRedisKeys.state(activityId));
        List<Object> args = new ArrayList<>();
        args.add(String.valueOf(status));
        args.add(String.valueOf(frozen));
        args.add(String.valueOf(startAtMs));
        args.add(String.valueOf(endAtMs));
        for (Map.Entry<Long, Integer> entry : stockByProduct.entrySet()) {
            keys.add(SeckillRedisKeys.stock(activityId, entry.getKey()));
            args.add(String.valueOf(entry.getValue()));
        }
        String result = redis.execute(initActivityScript, keys, args.toArray());
        return result == null ? "SYSTEM_BUSY" : result;
    }

    /** 设置活动冻结标记；state 不存在时返回 SYSTEM_BUSY，不创建半截 state */
    public String setFrozen(long activityId, boolean frozen) {
        String result = redis.execute(setFrozenScript,
                List.of(SeckillRedisKeys.state(activityId)),
                frozen ? "1" : "0");
        return result == null ? "SYSTEM_BUSY" : result;
    }

    /** 同步活动状态（0 未开始 / 1 进行中 / 2 已结束）；state 不存在时返回 SYSTEM_BUSY */
    public String setActivityStatus(long activityId, int status) {
        String result = redis.execute(setStatusScript,
                List.of(SeckillRedisKeys.state(activityId)),
                String.valueOf(status));
        return result == null ? "SYSTEM_BUSY" : result;
    }

    /**
     * 管理库存调整：Redis 侧按 requestId 幂等增减活动池库存并返回新值。
     *
     * @return OK|<newStock> / ALREADY / CONFLICT / INSUFFICIENT / ENDED / SYSTEM_BUSY / INVALID
     */
    public String adjustStock(long activityId, long productId, long delta, String requestId) {
        List<String> keys = List.of(
                SeckillRedisKeys.state(activityId),
                SeckillRedisKeys.stock(activityId, productId),
                SeckillRedisKeys.adjustMarker(activityId, productId, requestId));
        String result = redis.execute(adjustStockScript, keys, String.valueOf(delta));
        return result == null ? "SYSTEM_BUSY" : result;
    }

    /** 读取活动 state hash；缺失时返回空 map */
    public Map<String, String> getActivityState(long activityId) {
        Map<Object, Object> entries = redis.opsForHash().entries(SeckillRedisKeys.state(activityId));
        Map<String, String> state = new LinkedHashMap<>();
        if (entries != null) {
            for (Map.Entry<Object, Object> entry : entries.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    state.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                }
            }
        }
        return state;
    }

    /** 读取活动池库存原值；缺失返回 null */
    public String getPoolStock(long activityId, long productId) {
        return redis.opsForValue().get(SeckillRedisKeys.stock(activityId, productId));
    }

    /** 读取当前用户槽位原值；缺失返回 null */
    public String getUserSlot(long activityId, long productId, long userId) {
        return redis.opsForValue().get(SeckillRedisKeys.userSlot(activityId, productId, userId));
    }

    /** 在途资格数量 */
    public long inflightCard(long activityId, long productId) {
        Long size = redis.opsForZSet().zCard(SeckillRedisKeys.inflight(activityId, productId));
        return size == null ? 0L : size;
    }

    /** 找出受理时间早于 cutoffMs 的在途资格（score 升序） */
    public List<String> listStuckInflight(long activityId,
                                          long productId,
                                          long cutoffMs,
                                          int limit) {
        Set<String> members = redis.opsForZSet().rangeByScore(
                SeckillRedisKeys.inflight(activityId, productId),
                Double.NEGATIVE_INFINITY, cutoffMs, 0, Math.max(1, limit));
        return members == null ? List.of() : new ArrayList<>(members);
    }

    /** 读取在途元数据里的 userId；缺失返回 null */
    public String getInflightUserId(long activityId, long productId, String qualificationId) {
        Object value = redis.opsForHash().get(
                SeckillRedisKeys.inflightData(activityId, productId), qualificationId);
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 扫描 Stream 消费组中尚未 ACK 的消息，提取其中的 qualificationId 集合。
     * complete=false 表示消费组不存在/待确认数达到上限，调用方不能据此判定“不在途”。
     */
    public PendingScan scanPendingQualifications(long activityId,
                                                 long productId,
                                                 String group,
                                                 int limit) {
        int safeLimit = Math.max(1, limit);
        String streamKey = SeckillRedisKeys.stream(activityId, productId);
        try {
            StreamOperations<String, String, String> ops = redis.opsForStream();
            PendingMessages pending = ops.pending(
                    streamKey, group, Range.unbounded(), safeLimit, Duration.ZERO);
            Set<String> qualificationIds = new HashSet<>();
            if (pending == null) {
                return new PendingScan(true, qualificationIds);
            }
            for (PendingMessage message : pending) {
                String id = message.getId().getValue();
                List<MapRecord<String, String, String>> records = ops.range(
                        streamKey, Range.closed(id, id));
                if (records == null) {
                    continue;
                }
                for (MapRecord<String, String, String> record : records) {
                    Map<String, String> fields = record.getValue();
                    if (fields != null) {
                        String qualificationId = fields.get("qualificationId");
                        if (qualificationId != null && !qualificationId.isBlank()) {
                            qualificationIds.add(qualificationId);
                        }
                    }
                }
            }
            return new PendingScan(pending.size() < safeLimit, qualificationIds);
        } catch (RuntimeException e) {
            return new PendingScan(false, Set.of());
        }
    }

    public record PendingScan(boolean complete, Set<String> qualificationIds) {
    }

    private static DefaultRedisScript<String> loadScript(String path) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(path));
        script.setResultType(String.class);
        script.afterPropertiesSet();
        return script;
    }
}
