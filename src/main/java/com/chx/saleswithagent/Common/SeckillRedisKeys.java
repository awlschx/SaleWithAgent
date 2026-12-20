package com.chx.saleswithagent.Common;

/**
 * 秒杀 Redis 键约定。
 *
 * 同一活动的所有秒杀键共享 hash tag {a<activityId>}，保证 Lua 脚本里的
 * state/stock/user slot/stream/inflight 落在同一个 Redis Cluster slot。
 * 键用途与状态 hash 字段见 docs/Agent-完成步骤清单.md 第十一节。
 */
public final class SeckillRedisKeys {

    /** 用户槽位前缀：处理中，值为 P|<qualificationId> */
    public static final String SLOT_PROCESSING_PREFIX = "P|";
    /** 用户槽位前缀：已有成功订单，值为 S|<orderNo> */
    public static final String SLOT_SUCCESS_PREFIX = "S|";

    /** 活动状态 hash 字段 */
    public static final String STATE_STATUS = "status";
    public static final String STATE_FROZEN = "frozen";
    public static final String STATE_START_AT_MS = "startAtMs";
    public static final String STATE_END_AT_MS = "endAtMs";

    private SeckillRedisKeys() {
    }

    public static String state(long activityId) {
        return "sk:{a" + activityId + "}:state";
    }

    public static String stock(long activityId, long productId) {
        return "sk:{a" + activityId + "}:p:" + productId + ":stock";
    }

    public static String userSlot(long activityId, long productId, long userId) {
        return "sk:{a" + activityId + "}:p:" + productId + ":u:" + userId;
    }

    public static String stream(long activityId, long productId) {
        return "sk:{a" + activityId + "}:p:" + productId + ":stream";
    }

    public static String inflight(long activityId, long productId) {
        return "sk:{a" + activityId + "}:p:" + productId + ":inflight";
    }

    public static String releaseMarker(long activityId, long productId, String qualificationId) {
        return "sk:{a" + activityId + "}:p:" + productId + ":rel:" + qualificationId;
    }

    /** 活动结束回收可抢库存的幂等 marker：存已回收的数量，供 DB 失败重试复用 */
    public static String endReturnMarker(long activityId, long productId) {
        return "sk:{a" + activityId + "}:p:" + productId + ":end-return";
    }

    /** 在途元数据 hash：qualificationId -> userId，供卡住清扫不扫描用户槽位就能定位用户 */
    public static String inflightData(long activityId, long productId) {
        return "sk:{a" + activityId + "}:p:" + productId + ":inflight-data";
    }

    /** 管理库存调整幂等 marker：requestId -> 带符号 delta，供 Redis 投影重试 */
    public static String adjustMarker(long activityId, long productId, String requestId) {
        return "sk:{a" + activityId + "}:p:" + productId + ":adj:" + requestId;
    }
}
