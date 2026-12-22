package com.chx.saleswithagent;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Service.SeckillAlertService;
import com.chx.saleswithagent.VO.SeckillAlertItemVO;
import com.chx.saleswithagent.VO.SeckillAlertVO;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 告警历史状态机集成测试（真实 MySQL，事务回滚）：
 * 触发 -> 首次通知 -> 提醒 -> 确认/静默抑制 -> 恢复 -> 已恢复不可再确认。
 */
@SpringBootTest
@Transactional
class SeckillAlertServiceIntegrationTest {

    @Resource
    private SeckillAlertService seckillAlertService;

    @Test
    void triggerAckSilenceReminderAndResolveFlow() {
        String key1 = "it_alert_" + System.nanoTime();
        String key2 = key1 + "_silence";
        SeckillAlertItemVO signal1 = signal(key1, "测试告警一", "1");
        SeckillAlertItemVO signal2 = signal(key2, "测试告警二", "2");

        SeckillAlertService.AlertSyncResult first = seckillAlertService.sync(List.of(signal1, signal2), 15);
        SeckillAlertVO event1 = find(first.notifyEvents(), key1);
        SeckillAlertVO event2 = find(first.notifyEvents(), key2);
        assertNotNull(event1);
        assertNotNull(event2);
        assertTrue(event1.getId() > 0);
        assertFalse(event1.isAcked());
        assertFalse(event1.isSilenced());
        assertFalse(event1.isSuppressed());
        assertEquals("OPEN", event1.getStatus());

        // 标记首次通知后，立即再巡检（提醒间隔 15 分钟）不应重复通知
        seckillAlertService.markNotified(List.of(event1.getId(), event2.getId()));
        SeckillAlertService.AlertSyncResult immediate = seckillAlertService.sync(List.of(signal1, signal2), 15);
        assertFalse(immediate.notifyEvents().stream().anyMatch(e -> key1.equals(e.getAlertKey())));
        assertFalse(immediate.notifyEvents().stream().anyMatch(e -> key2.equals(e.getAlertKey())));

        // reminderMinutes=0 时，已通知但未确认/未静默的告警重新进入提醒
        SeckillAlertService.AlertSyncResult reminder = seckillAlertService.sync(List.of(signal1, signal2), 0);
        assertTrue(reminder.notifyEvents().stream().anyMatch(e -> event1.getId().equals(e.getId())));
        assertTrue(reminder.notifyEvents().stream().anyMatch(e -> event2.getId().equals(e.getId())));

        // 确认 event1、静默 event2，之后都不应再收到提醒
        SeckillAlertVO acked = seckillAlertService.ack(event1.getId(), 1L, "已安排排查");
        assertTrue(acked.isAcked());
        assertTrue(acked.isSuppressed());
        assertEquals("已安排排查", acked.getAckNote());
        assertEquals("admin", acked.getAckedByName());

        SeckillAlertVO silenced = seckillAlertService.silence(event2.getId(), 1L, 60, "已知晓，处理中");
        assertTrue(silenced.isSilenced());
        assertTrue(silenced.isSuppressed());
        assertNotNull(silenced.getSilencedUntil());
        assertEquals("admin", silenced.getSilencedByName());

        SeckillAlertService.AlertSyncResult suppressed = seckillAlertService.sync(List.of(signal1, signal2), 0);
        assertFalse(suppressed.notifyEvents().stream().anyMatch(e -> event1.getId().equals(e.getId())));
        assertFalse(suppressed.notifyEvents().stream().anyMatch(e -> event2.getId().equals(e.getId())));

        // 告警条件消失：标记 RESOLVED；此前通知过的事件进入恢复通知列表
        SeckillAlertService.AlertSyncResult resolved = seckillAlertService.sync(List.of(), 15);
        assertTrue(resolved.resolvedNotifiedEvents().stream().anyMatch(e -> event1.getId().equals(e.getId())));
        assertTrue(resolved.resolvedNotifiedEvents().stream().anyMatch(e -> event2.getId().equals(e.getId())));

        PageResult<SeckillAlertVO> history = seckillAlertService.list("RESOLVED", 30, key1, 1, 20);
        assertTrue(history.getTotal() >= 2);
        SeckillAlertVO resolvedEvent = history.getItems().stream()
                .filter(e -> event1.getId().equals(e.getId())).findFirst().orElse(null);
        assertNotNull(resolvedEvent);
        assertEquals("RESOLVED", resolvedEvent.getStatus());
        assertNotNull(resolvedEvent.getResolvedAt());
        assertFalse(resolvedEvent.isSuppressed());

        // 已恢复告警不能再确认/静默
        assertThrows(BizException.class, () -> seckillAlertService.ack(event1.getId(), 1L, "late"));
        assertThrows(BizException.class, () -> seckillAlertService.silence(event1.getId(), 1L, 60, "late"));
        assertThrows(BizException.class, () -> seckillAlertService.silence(event2.getId(), 1L, 0, "bad"));
        assertThrows(BizException.class, () -> seckillAlertService.silence(event2.getId(), 1L, 15, " "));
        assertThrows(BizException.class, () -> seckillAlertService.list("BAD", 30, null, 1, 10));

        // 恢复后再次触发：生成新的 OPEN 记录，不覆盖历史
        SeckillAlertService.AlertSyncResult reopened = seckillAlertService.sync(List.of(signal1), 15);
        SeckillAlertVO newEvent = find(reopened.notifyEvents(), key1);
        assertNotNull(newEvent);
        assertNotEquals(event1.getId(), newEvent.getId());
        assertEquals("OPEN", newEvent.getStatus());
    }

    private SeckillAlertItemVO signal(String key, String message, String metric) {
        SeckillAlertItemVO item = new SeckillAlertItemVO();
        item.setAlertKey(key);
        item.setAlertType("IT_TEST");
        item.setSeverity("WARNING");
        item.setMessage(message);
        item.setMetricValue(new BigDecimal(metric));
        item.setThresholdValue(BigDecimal.ZERO);
        return item;
    }

    private SeckillAlertVO find(List<SeckillAlertVO> events, String key) {
        return events.stream().filter(e -> key.equals(e.getAlertKey())).findFirst().orElse(null);
    }
}
