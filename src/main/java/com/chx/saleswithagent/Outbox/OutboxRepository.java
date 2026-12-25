package com.chx.saleswithagent.Outbox;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Outbox 仓储。
 *
 * 关键点：
 * 1. append 必须和业务写在同一事务里，保证“订单事实 + 待发事件”原子；
 * 2. claimBatch 用 FOR UPDATE SKIP LOCKED + 租约（locked_until），多实例不会重复领取；
 * 3. 状态机：0 NEW → 1 PROCESSING → 2 SENT / 3 FAILED（DLQ）。
 */
@Repository
public class OutboxRepository {

    public static final int STATUS_NEW = 0;
    public static final int STATUS_PROCESSING = 1;
    public static final int STATUS_SENT = 2;
    public static final int STATUS_FAILED = 3;

    private static final String COLUMNS =
            "id, event_id, aggregate_type, aggregate_id, event_type, payload, status, retry_count, " +
                    "next_retry_at, locked_until, lease_token, last_error, trace_id, created_at, published_at";

    private static final RowMapper<OutboxEvent> MAPPER = (rs, i) -> map(rs);

    private final JdbcTemplate jdbc;

    public OutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 与业务写在同一事务内调用 */
    public void append(String eventId,
                       String aggregateType,
                       String aggregateId,
                       String eventType,
                       String payloadJson,
                       String traceId) {
        jdbc.update(
                "INSERT INTO outbox_event " +
                        "(event_id, aggregate_type, aggregate_id, event_type, payload, status, next_retry_at, trace_id) " +
                        "VALUES (?, ?, ?, ?, ?, " + STATUS_NEW + ", NOW(), ?)",
                eventId, aggregateType, aggregateId, eventType, payloadJson, traceId);
    }

    /**
     * 领取一批待投递事件，并把它们标记为 PROCESSING、设置租约。
     *
     * 这里用“先 SELECT ... FOR UPDATE SKIP LOCKED，再 UPDATE”两段式：
     * 锁只在 claim 事务内持有，relay 真正分发时不再长时间占用行锁。
     */
    @Transactional
    public List<OutboxEvent> claimBatch(int limit, int lockSeconds) {
        // limit / lockSeconds 都来自配置的 int，直接拼进 SQL，避免 LIMIT ? / INTERVAL ? 的驱动兼容问题
        String selectSql = "SELECT " + COLUMNS + " FROM outbox_event " +
                "WHERE (status = " + STATUS_NEW +
                " OR (status = " + STATUS_PROCESSING + " AND locked_until < NOW())) " +
                "AND next_retry_at <= NOW() " +
                "ORDER BY id LIMIT " + limit + " FOR UPDATE SKIP LOCKED";
        List<OutboxEvent> events = jdbc.query(selectSql, MAPPER);
        if (events.isEmpty()) {
            return events;
        }

        String placeholders = String.join(",", Collections.nCopies(events.size(), "?"));
        String leaseToken = UUID.randomUUID().toString();
        List<Object> args = new ArrayList<>(events.size() + 1);
        args.add(leaseToken); // SET lease_token = ? 在 IN 之前
        for (OutboxEvent event : events) {
            args.add(event.getId());
            event.setLeaseToken(leaseToken);
        }
        jdbc.update(
                "UPDATE outbox_event SET status = " + STATUS_PROCESSING +
                        ", locked_until = DATE_ADD(NOW(), INTERVAL " + lockSeconds + " SECOND) " +
                        ", lease_token = ? WHERE id IN (" + placeholders + ")",
                args.toArray());
        return events;
    }

    /** 续租当前批次剩余事件：只有仍由同一令牌持有的 PROCESSING 行才会被延长。 */
    public int renewLease(Collection<Long> ids, String leaseToken, int lockSeconds) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        List<Object> args = new ArrayList<>(ids.size() + 1);
        args.add(leaseToken);
        args.addAll(ids);
        return jdbc.update(
                "UPDATE outbox_event SET locked_until = DATE_ADD(NOW(), INTERVAL " + lockSeconds + " SECOND) " +
                        "WHERE lease_token = ? AND status = " + STATUS_PROCESSING +
                        " AND id IN (" + placeholders + ")",
                args.toArray());
    }

    public int markSent(Long id, String leaseToken) {
        return jdbc.update(
                "UPDATE outbox_event SET status = " + STATUS_SENT +
                        ", published_at = NOW(), locked_until = NULL, lease_token = NULL, last_error = NULL " +
                        "WHERE id = ? AND status = " + STATUS_PROCESSING + " AND lease_token = ?",
                id, leaseToken);
    }

    public int markRetry(Long id, String leaseToken, int retryCount, int delaySeconds, String error) {
        return jdbc.update(
                "UPDATE outbox_event SET status = " + STATUS_NEW +
                        ", retry_count = ?, next_retry_at = DATE_ADD(NOW(), INTERVAL " + delaySeconds + " SECOND), " +
                        "locked_until = NULL, lease_token = NULL, last_error = ? " +
                        "WHERE id = ? AND status = " + STATUS_PROCESSING + " AND lease_token = ?",
                retryCount, truncate(error), id, leaseToken);
    }

    public int markFailed(Long id, String leaseToken, String error) {
        return jdbc.update(
                "UPDATE outbox_event SET status = " + STATUS_FAILED +
                        ", locked_until = NULL, lease_token = NULL, last_error = ? " +
                        "WHERE id = ? AND status = " + STATUS_PROCESSING + " AND lease_token = ?",
                truncate(error), id, leaseToken);
    }

    /** 死信人工重放：仅 FAILED 事件允许回到 NEW，并重置退避与租约。 */
    public int requeueFailed(Long id) {
        return jdbc.update(
                "UPDATE outbox_event SET status = " + STATUS_NEW + ", retry_count = 0, next_retry_at = NOW(), " +
                        "locked_until = NULL, lease_token = NULL, last_error = NULL " +
                        "WHERE id = ? AND status = " + STATUS_FAILED,
                id);
    }

    public int requeueFailedByEventId(String eventId) {
        return jdbc.update(
                "UPDATE outbox_event SET status = " + STATUS_NEW + ", retry_count = 0, next_retry_at = NOW(), " +
                        "locked_until = NULL, lease_token = NULL, last_error = NULL " +
                        "WHERE event_id = ? AND status = " + STATUS_FAILED,
                eventId);
    }

    public OutboxEvent findByEventId(String eventId) {
        List<OutboxEvent> rows = jdbc.query(
                "SELECT " + COLUMNS + " FROM outbox_event WHERE event_id = ?", MAPPER, eventId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public long countPending() {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_event WHERE status IN (" + STATUS_NEW + "," + STATUS_PROCESSING + ")",
                Long.class);
        return count == null ? 0 : count;
    }

    private static OutboxEvent map(ResultSet rs) throws SQLException {
        OutboxEvent e = new OutboxEvent();
        e.setId(rs.getLong("id"));
        e.setEventId(rs.getString("event_id"));
        e.setAggregateType(rs.getString("aggregate_type"));
        e.setAggregateId(rs.getString("aggregate_id"));
        e.setEventType(rs.getString("event_type"));
        e.setPayload(rs.getString("payload"));
        e.setStatus(rs.getInt("status"));
        e.setRetryCount(rs.getInt("retry_count"));
        e.setNextRetryAt(toLocal(rs.getTimestamp("next_retry_at")));
        e.setLockedUntil(toLocal(rs.getTimestamp("locked_until")));
        e.setLeaseToken(rs.getString("lease_token"));
        e.setLastError(rs.getString("last_error"));
        e.setTraceId(rs.getString("trace_id"));
        e.setCreatedAt(toLocal(rs.getTimestamp("created_at")));
        e.setPublishedAt(toLocal(rs.getTimestamp("published_at")));
        return e;
    }

    private static LocalDateTime toLocal(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    private static String truncate(String text) {
        if (text == null) {
            return null;
        }
        return text.length() <= 500 ? text : text.substring(0, 500);
    }
}
