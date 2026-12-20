package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.Common.SeckillRedisKeys;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 秒杀 Redis 脚本仓储。
 *
 * 受理脚本 seckill_accept.lua 把“读活动状态 → 查用户槽位 → 查/扣库存 →
 * 写用户槽位 → ZADD 在途 → XADD Stream”放在一个 Lua 中原子执行；
 * 槽位投影脚本在落单/失败后由消费者通过 afterCommit 回调尽力更新（DB 才是权威）。
 */
@Repository
public class SeckillRedisRepository {

    /** 用户槽位 TTL：活动结束后的保留时间（1 天） */
    private static final long SLOT_TTL_AFTER_END_MS = 24L * 60 * 60 * 1000;

    private final StringRedisTemplate redis;
    private final DefaultRedisScript<String> acceptScript;
    private final DefaultRedisScript<String> slotOrderedScript;
    private final DefaultRedisScript<String> slotClearScript;

    public SeckillRedisRepository(StringRedisTemplate redis) {
        this.redis = redis;
        this.acceptScript = loadScript("redis/seckill_accept.lua");
        this.slotOrderedScript = loadScript("redis/seckill_slot_ordered.lua");
        this.slotClearScript = loadScript("redis/seckill_slot_clear.lua");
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
                SeckillRedisKeys.inflight(activityId, productId));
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

    /** 落单成功投影：P|<qualId> -> S|<orderNo>，并 ZREM 在途 */
    public void markOrdered(long activityId,
                            long productId,
                            long userId,
                            String qualificationId,
                            String orderNo) {
        List<String> keys = List.of(
                SeckillRedisKeys.userSlot(activityId, productId, userId),
                SeckillRedisKeys.inflight(activityId, productId));
        redis.execute(slotOrderedScript, keys, qualificationId, orderNo);
    }

    /** 终态失败/释放投影：删除匹配的处理中槽位，并 ZREM 在途 */
    public void clearProcessingSlot(long activityId,
                                    long productId,
                                    long userId,
                                    String qualificationId) {
        List<String> keys = List.of(
                SeckillRedisKeys.userSlot(activityId, productId, userId),
                SeckillRedisKeys.inflight(activityId, productId));
        redis.execute(slotClearScript, keys, qualificationId);
    }

    private static DefaultRedisScript<String> loadScript(String path) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(path));
        script.setResultType(String.class);
        script.afterPropertiesSet();
        return script;
    }
}
