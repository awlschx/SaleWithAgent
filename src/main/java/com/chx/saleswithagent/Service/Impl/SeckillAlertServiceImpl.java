package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.Repository.SeckillAlertEventRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Service.SeckillAlertService;
import com.chx.saleswithagent.VO.SeckillAlertItemVO;
import com.chx.saleswithagent.VO.SeckillAlertVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 告警事件状态机：
 * OPEN（acks/silence 只影响提醒，不改变 OPEN） -> RESOLVED（条件消失）。
 * 同一 alert_key 同时只允许一条 OPEN，由 open_alert_key 唯一索引兜底多实例并发。
 * 飞书提醒在“未确认且未静默”时首次立即发送，之后按 reminderMinutes 周期提醒；确认或静默后停止提醒。
 */
@Service
@Slf4j
public class SeckillAlertServiceImpl implements SeckillAlertService {

    private static final int MAX_SILENCE_MINUTES = 7 * 24 * 60;

    @Resource
    private SeckillAlertEventRepository alertEventRepository;

    @Override
    @Transactional
    public AlertSyncResult sync(List<SeckillAlertItemVO> activeAlerts, int reminderMinutes) {
        LocalDateTime now = LocalDateTime.now();
        int safeReminderMinutes = Math.max(0, reminderMinutes);
        Map<String, SeckillAlertItemVO> activeMap = new LinkedHashMap<>();
        if (activeAlerts != null) {
            for (SeckillAlertItemVO item : activeAlerts) {
                if (item == null || item.getAlertKey() == null || item.getAlertKey().isBlank()) {
                    continue;
                }
                activeMap.put(item.getAlertKey(), item);
            }
        }

        List<SeckillAlertVO> openEvents = alertEventRepository.findOpenEvents();
        Map<String, SeckillAlertVO> openByKey = new LinkedHashMap<>();
        for (SeckillAlertVO event : openEvents) {
            openByKey.put(event.getAlertKey(), event);
        }

        List<SeckillAlertVO> notifyEvents = new ArrayList<>();
        for (Map.Entry<String, SeckillAlertItemVO> entry : activeMap.entrySet()) {
            String key = entry.getKey();
            SeckillAlertItemVO item = entry.getValue();
            SeckillAlertVO event = openByKey.get(key);
            if (event == null) {
                try {
                    long id = alertEventRepository.insertOpen(item, now);
                    event = alertEventRepository.findById(id);
                    if (event != null) {
                        log.warn("秒杀告警触发 id={} key={} severity={} message={}",
                                event.getId(), key, item.getSeverity(), item.getMessage());
                    }
                } catch (DuplicateKeyException e) {
                    // 多实例并发巡检：另一实例已插入 OPEN，复用现有事件而不是重复建历史
                    event = alertEventRepository.findOpenByKey(key);
                }
            } else {
                alertEventRepository.updateOpen(event.getId(), item, now);
                event.setSeverity(item.getSeverity());
                event.setMessage(item.getMessage());
                event.setMetricValue(item.getMetricValue());
                event.setThresholdValue(item.getThresholdValue());
                event.setLastSeenAt(now);
            }
            if (event == null) {
                continue;
            }
            decorate(event, now);
            if (!event.isSuppressed() && reminderDue(event.getNotifiedAt(), now, safeReminderMinutes)) {
                notifyEvents.add(event);
            }
        }

        List<SeckillAlertVO> resolvedNotifiedEvents = new ArrayList<>();
        for (SeckillAlertVO event : openEvents) {
            if (activeMap.containsKey(event.getAlertKey())) {
                continue;
            }
            int rows = alertEventRepository.markResolved(event.getId(), now);
            if (rows == 0) {
                continue;
            }
            event.setStatus("RESOLVED");
            event.setResolvedAt(now);
            decorate(event, now);
            log.info("秒杀告警恢复 id={} key={} message={}", event.getId(), event.getAlertKey(), event.getMessage());
            if (event.isNotified()) {
                resolvedNotifiedEvents.add(event);
            }
        }
        return new AlertSyncResult(notifyEvents, resolvedNotifiedEvents);
    }

    @Override
    public void markNotified(List<Long> alertEventIds) {
        if (alertEventIds == null || alertEventIds.isEmpty()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        for (Long id : alertEventIds) {
            if (id != null) {
                alertEventRepository.markNotified(id, now);
            }
        }
    }

    @Override
    public PageResult<SeckillAlertVO> list(String status, int days, String keyword, int page, int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(50, Math.max(1, size));
        int safeDays = Math.max(0, Math.min(3650, days));
        String safeStatus = normalizeStatus(status);
        String safeKeyword = keyword == null ? null : keyword.trim();
        if (safeKeyword != null && safeKeyword.length() > 128) {
            throw new BizException(ErrorCode.COMMON_ERROR, "告警关键字长度不能超过 128");
        }
        if (safeKeyword != null && safeKeyword.isEmpty()) {
            safeKeyword = null;
        }
        long total = alertEventRepository.count(safeStatus, safeDays, safeKeyword);
        List<SeckillAlertVO> items = new ArrayList<>();
        if (total > 0) {
            items = alertEventRepository.list(safeStatus, safeDays, safeKeyword,
                    (safePage - 1) * safeSize, safeSize);
            LocalDateTime now = LocalDateTime.now();
            for (SeckillAlertVO item : items) {
                decorate(item, now);
            }
        }
        return PageResult.of(items, total, safePage, safeSize);
    }

    @Override
    @Transactional
    public SeckillAlertVO ack(long alertEventId, Long operatorId, String note) {
        requireOperator(operatorId);
        SeckillAlertVO event = requireOpenEvent(alertEventId);
        String safeNote = note == null ? null : note.trim();
        if (safeNote != null && safeNote.length() > 255) {
            throw new BizException(ErrorCode.COMMON_ERROR, "确认备注不能超过 255 字");
        }
        if (safeNote != null && safeNote.isEmpty()) {
            safeNote = null;
        }
        alertEventRepository.ack(alertEventId, operatorId, safeNote, LocalDateTime.now());
        log.info("管理员确认告警 alertId={} key={} operatorId={}", alertEventId, event.getAlertKey(), operatorId);
        return decorate(alertEventRepository.findById(alertEventId), LocalDateTime.now());
    }

    @Override
    @Transactional
    public SeckillAlertVO silence(long alertEventId, Long operatorId, Integer minutes, String reason) {
        requireOperator(operatorId);
        if (minutes == null || minutes < 1 || minutes > MAX_SILENCE_MINUTES) {
            throw new BizException(ErrorCode.COMMON_ERROR, "静默时长必须在 1~" + MAX_SILENCE_MINUTES + " 分钟之间");
        }
        String safeReason = reason == null ? "" : reason.trim();
        if (safeReason.isEmpty()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "请填写静默原因");
        }
        if (safeReason.length() > 255) {
            throw new BizException(ErrorCode.COMMON_ERROR, "静默原因不能超过 255 字");
        }
        SeckillAlertVO event = requireOpenEvent(alertEventId);
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime until = now.plusMinutes(minutes);
        alertEventRepository.silence(alertEventId, operatorId, until, safeReason, now);
        log.info("管理员静默告警 alertId={} key={} operatorId={} until={} reason={}",
                alertEventId, event.getAlertKey(), operatorId, until, safeReason);
        return decorate(alertEventRepository.findById(alertEventId), LocalDateTime.now());
    }

    private void requireOperator(Long operatorId) {
        if (operatorId == null || operatorId <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员身份无效");
        }
    }

    private SeckillAlertVO requireOpenEvent(long alertEventId) {
        if (alertEventId <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "告警 ID 不合法");
        }
        SeckillAlertVO event = alertEventRepository.findById(alertEventId);
        if (event == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "告警记录不存在");
        }
        if (!"OPEN".equals(event.getStatus())) {
            throw new BizException(ErrorCode.COMMON_ERROR, "告警已恢复，不能再确认或静默");
        }
        return event;
    }

    private boolean reminderDue(LocalDateTime lastNotifiedAt, LocalDateTime now, int reminderMinutes) {
        if (lastNotifiedAt == null) {
            return true;
        }
        return !lastNotifiedAt.isAfter(now.minusMinutes(reminderMinutes));
    }

    private String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return "ALL";
        }
        String normalized = status.trim().toUpperCase();
        if (!"ALL".equals(normalized) && !"OPEN".equals(normalized) && !"RESOLVED".equals(normalized)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "告警状态筛选仅支持 ALL/open/resolved");
        }
        return normalized;
    }

    private SeckillAlertVO decorate(SeckillAlertVO event, LocalDateTime now) {
        if (event == null) {
            return null;
        }
        boolean silenced = "OPEN".equals(event.getStatus())
                && event.getSilencedUntil() != null
                && event.getSilencedUntil().isAfter(now);
        event.setSilenced(silenced);
        event.setSuppressed("OPEN".equals(event.getStatus()) && (event.isAcked() || silenced));
        return event;
    }
}
