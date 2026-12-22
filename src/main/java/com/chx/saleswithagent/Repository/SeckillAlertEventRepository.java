package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.VO.SeckillAlertItemVO;
import com.chx.saleswithagent.VO.SeckillAlertVO;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** 告警事件历史/确认/静默数据访问。 */
@Repository
public class SeckillAlertEventRepository {

    private final JdbcTemplate jdbc;

    public SeckillAlertEventRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final String BASE_SELECT =
            "SELECT e.id, e.alert_key, e.alert_type, e.severity, e.message, e.metric_value, e.threshold_value, " +
                    "e.status, e.first_triggered_at, e.last_seen_at, e.resolved_at, e.occurrence_count, " +
                    "e.acked, e.acked_by, e.acked_at, e.ack_note, e.silenced_until, e.silenced_by, " +
                    "e.silenced_at, e.silence_reason, e.notified, e.notified_at, " +
                    "a.username AS acked_by_name, s.username AS silenced_by_name " +
                    "FROM seckill_alert_event e " +
                    "LEFT JOIN admin_user a ON a.id = e.acked_by " +
                    "LEFT JOIN admin_user s ON s.id = e.silenced_by ";

    public List<SeckillAlertVO> findOpenEvents() {
        return jdbc.query(BASE_SELECT + "WHERE e.status = 'OPEN' ORDER BY e.id ASC", (rs, i) -> map(rs));
    }

    public SeckillAlertVO findOpenByKey(String alertKey) {
        List<SeckillAlertVO> list = jdbc.query(
                BASE_SELECT + "WHERE e.status = 'OPEN' AND e.alert_key = ? LIMIT 1",
                (rs, i) -> map(rs), alertKey);
        return list.isEmpty() ? null : list.get(0);
    }

    public SeckillAlertVO findById(long id) {
        List<SeckillAlertVO> list = jdbc.query(BASE_SELECT + "WHERE e.id = ?", (rs, i) -> map(rs), id);
        return list.isEmpty() ? null : list.get(0);
    }

    public long insertOpen(SeckillAlertItemVO item, LocalDateTime now) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO seckill_alert_event " +
                            "(alert_key, alert_type, severity, message, metric_value, threshold_value, status, " +
                            "first_triggered_at, last_seen_at, occurrence_count, acked, notified) " +
                            "VALUES (?, ?, ?, ?, ?, ?, 'OPEN', ?, ?, 1, 0, 0)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, item.getAlertKey());
            ps.setString(2, item.getAlertType());
            ps.setString(3, item.getSeverity());
            ps.setString(4, item.getMessage());
            ps.setBigDecimal(5, item.getMetricValue());
            ps.setBigDecimal(6, item.getThresholdValue());
            ps.setTimestamp(7, Timestamp.valueOf(now));
            ps.setTimestamp(8, Timestamp.valueOf(now));
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("seckill_alert_event 主键生成失败");
        }
        return key.longValue();
    }

    public int updateOpen(long id, SeckillAlertItemVO item, LocalDateTime now) {
        return jdbc.update(
                "UPDATE seckill_alert_event SET severity = ?, message = ?, metric_value = ?, threshold_value = ?, " +
                        "last_seen_at = ? WHERE id = ? AND status = 'OPEN'",
                item.getSeverity(), item.getMessage(), item.getMetricValue(), item.getThresholdValue(),
                Timestamp.valueOf(now), id);
    }

    public int markResolved(long id, LocalDateTime now) {
        return jdbc.update(
                "UPDATE seckill_alert_event SET status = 'RESOLVED', resolved_at = ? " +
                        "WHERE id = ? AND status = 'OPEN'",
                Timestamp.valueOf(now), id);
    }

    public int markNotified(long id, LocalDateTime now) {
        return jdbc.update(
                "UPDATE seckill_alert_event SET notified = 1, notified_at = ? WHERE id = ? AND status = 'OPEN'",
                Timestamp.valueOf(now), id);
    }

    public int ack(long id, long operatorId, String note, LocalDateTime now) {
        return jdbc.update(
                "UPDATE seckill_alert_event SET acked = 1, acked_by = ?, acked_at = ?, ack_note = ? " +
                        "WHERE id = ? AND status = 'OPEN'",
                operatorId, Timestamp.valueOf(now), note, id);
    }

    public int silence(long id, long operatorId, LocalDateTime until, String reason, LocalDateTime now) {
        return jdbc.update(
                "UPDATE seckill_alert_event SET silenced_until = ?, silenced_by = ?, silenced_at = ?, " +
                        "silence_reason = ? WHERE id = ? AND status = 'OPEN'",
                Timestamp.valueOf(until), operatorId, Timestamp.valueOf(now), reason, id);
    }

    public long count(String status, Integer days, String keyword) {
        List<Object> args = new ArrayList<>();
        String where = buildWhere(status, days, keyword, args);
        Long value = jdbc.queryForObject("SELECT COUNT(*) FROM seckill_alert_event e" + where,
                Long.class, args.toArray());
        return value == null ? 0 : value;
    }

    public List<SeckillAlertVO> list(String status, Integer days, String keyword, int offset, int limit) {
        List<Object> args = new ArrayList<>();
        String where = buildWhere(status, days, keyword, args);
        args.add(Math.max(1, limit));
        args.add(Math.max(0, offset));
        return jdbc.query(
                BASE_SELECT + where + " ORDER BY e.first_triggered_at DESC, e.id DESC LIMIT ? OFFSET ?",
                (rs, i) -> map(rs), args.toArray());
    }

    private String buildWhere(String status, Integer days, String keyword, List<Object> args) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (status != null && !"ALL".equalsIgnoreCase(status)) {
            where.append(" AND e.status = ?");
            args.add(status);
        }
        if (days != null && days > 0) {
            where.append(" AND e.first_triggered_at >= ?");
            args.add(Timestamp.valueOf(LocalDateTime.now().minusDays(days)));
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND (e.alert_key LIKE ? OR e.alert_type LIKE ? OR e.message LIKE ?)");
            String like = "%" + keyword.trim() + "%";
            args.add(like);
            args.add(like);
            args.add(like);
        }
        return where.toString();
    }

    private SeckillAlertVO map(ResultSet rs) throws SQLException {
        SeckillAlertVO vo = new SeckillAlertVO();
        vo.setId(rs.getLong("id"));
        vo.setAlertKey(rs.getString("alert_key"));
        vo.setAlertType(rs.getString("alert_type"));
        vo.setSeverity(rs.getString("severity"));
        vo.setMessage(rs.getString("message"));
        vo.setMetricValue(rs.getBigDecimal("metric_value"));
        vo.setThresholdValue(rs.getBigDecimal("threshold_value"));
        vo.setStatus(rs.getString("status"));
        vo.setFirstTriggeredAt(toLocal(rs.getTimestamp("first_triggered_at")));
        vo.setLastSeenAt(toLocal(rs.getTimestamp("last_seen_at")));
        vo.setResolvedAt(toLocal(rs.getTimestamp("resolved_at")));
        vo.setOccurrenceCount((Integer) rs.getObject("occurrence_count", Integer.class));
        vo.setAcked(rs.getBoolean("acked"));
        vo.setAckedBy((Long) rs.getObject("acked_by", Long.class));
        vo.setAckedByName(rs.getString("acked_by_name"));
        vo.setAckedAt(toLocal(rs.getTimestamp("acked_at")));
        vo.setAckNote(rs.getString("ack_note"));
        vo.setSilencedUntil(toLocal(rs.getTimestamp("silenced_until")));
        vo.setSilencedBy((Long) rs.getObject("silenced_by", Long.class));
        vo.setSilencedByName(rs.getString("silenced_by_name"));
        vo.setSilencedAt(toLocal(rs.getTimestamp("silenced_at")));
        vo.setSilenceReason(rs.getString("silence_reason"));
        vo.setNotified(rs.getBoolean("notified"));
        vo.setNotifiedAt(toLocal(rs.getTimestamp("notified_at")));
        return vo;
    }

    private LocalDateTime toLocal(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }
}
