package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.VO.SeckillAlertItemVO;
import com.chx.saleswithagent.VO.SeckillAlertVO;

import java.util.List;

/** 秒杀告警事件历史、确认/静默与巡检同步 */
public interface SeckillAlertService {

    /** 一次巡检同步结果：本次需通知的告警、本次恢复且此前通知过的告警 */
    record AlertSyncResult(List<SeckillAlertVO> notifyEvents,
                           List<SeckillAlertVO> resolvedNotifiedEvents) {
    }

    /**
     * 用本次巡检的完整活跃告警集合同步 DB：
     * - 新 key：插入 OPEN 记录；
     * - 已有 OPEN：刷新 message/指标/last_seen；
     * - DB 中 OPEN 但本次未命中：标记 RESOLVED；
     * - 未被确认/静默，且首次通知或距上次通知超过 reminderMinutes 的活跃告警进入 notifyEvents。
     */
    AlertSyncResult sync(List<SeckillAlertItemVO> activeAlerts, int reminderMinutes);

    void markNotified(List<Long> alertEventIds);

    PageResult<SeckillAlertVO> list(String status, int days, String keyword, int page, int size);

    SeckillAlertVO ack(long alertEventId, Long operatorId, String note);

    SeckillAlertVO silence(long alertEventId, Long operatorId, Integer minutes, String reason);
}
