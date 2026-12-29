package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.Outbox.OutboxEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 失败事件仓储：Outbox FAILED 与 Kafka DLT 统一登记到 dead_letter_event，
 * 支持查询、状态流转、重放审计；真正的重放由 FailureRecoveryService 完成。
 */
@Repository
public class FailureEventRepository {

    public record FailureEvent(
            long id, String sourceType, String sourceRef, String topic, Integer partitionNo, Long offsetNo,
            String originalTopic, Integer originalPartition, Long originalOffset, String eventId,
            String eventType, String aggregateId, String messageKey, String payload, String errorMessage,
            String traceId, String status, int replayCount, LocalDateTime lastReplayedAt,
            String lastReplayResult, LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    public record ReplayAudit(long id, long failureId, long operatorId, String requestId,
                              String result, String detail, LocalDateTime createdAt) {
    }

    private static final String COLUMNS =
            "id, source_type, source_ref, topic, partition_no, offset_no, original_topic, original_partition, " +
                    "original_offset, event_id, event_type, aggregate_id, message_key, payload, error_message, " +
                    "trace_id, status, replay_count, last_replayed_at, last_replay_result, created_at, updated_at";

    private static final RowMapper<FailureEvent> MAPPER = (rs, i) -> new FailureEvent(
            rs.getLong("id"),
            rs.getString("source_type"),
            rs.getString("source_ref"),
            rs.getString("topic"),
            (Integer) rs.getObject("partition_no", Integer.class),
            (Long) rs.getObject("offset_no", Long.class),
            rs.getString("original_topic"),
            (Integer) rs.getObject("original_partition", Integer.class),
            (Long) rs.getObject("original_offset", Long.class),
            rs.getString("event_id"),
            rs.getString("event_type"),
            rs.getString("aggregate_id"),
            rs.getString("message_key"),
            rs.getString("payload"),
            rs.getString("error_message"),
            rs.getString("trace_id"),
            rs.getString("status"),
            rs.getInt("replay_count"),
            toLocal(rs.getTimestamp("last_replayed_at")),
            rs.getString("last_replay_result"),
            toLocal(rs.getTimestamp("created_at")),
            toLocal(rs.getTimestamp("updated_at")));

    private final JdbcTemplate jdbc;

    public FailureEventRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static LocalDateTime toLocal(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    public void registerOutboxFailure(OutboxEvent event, String error) {
        jdbc.update("INSERT INTO dead_letter_event " +
                        "(source_type, source_ref, event_id, event_type, aggregate_id, message_key, payload, " +
                        "error_message, trace_id, status) VALUES ('OUTBOX', ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN') " +
                        "ON DUPLICATE KEY UPDATE event_type = VALUES(event_type), aggregate_id = VALUES(aggregate_id), " +
                        "message_key = VALUES(message_key), payload = VALUES(payload), error_message = VALUES(error_message), " +
                        "trace_id = VALUES(trace_id), status = 'OPEN', updated_at = NOW(3)",
                event.getEventId(), event.getEventId(), event.getEventType(), event.getAggregateId(),
                event.getAggregateId(), event.getPayload(), truncate(error, 1024), event.getTraceId());
    }

    public void registerKafkaDlt(String topic, int partition, long offset, String key, String payload,
                                 String originalTopic, Integer originalPartition, Long originalOffset,
                                 String eventId, String eventType, String messageKey, String traceId,
                                 String errorMessage) {
        String sourceRef = topic + ":" + partition + ":" + offset;
        jdbc.update("INSERT IGNORE INTO dead_letter_event " +
                        "(source_type, source_ref, topic, partition_no, offset_no, original_topic, original_partition, " +
                        "original_offset, event_id, event_type, aggregate_id, message_key, payload, error_message, trace_id, status) " +
                        "VALUES ('KAFKA_DLT', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN')",
                sourceRef, topic, partition, offset, originalTopic, originalPartition, originalOffset,
                eventId, eventType, messageKey, key, payload, truncate(errorMessage, 1024), traceId);
    }

    public List<FailureEvent> list(String status, String sourceType, int offset, int size) {
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM dead_letter_event WHERE 1=1 ");
        java.util.ArrayList<Object> args = new java.util.ArrayList<>();
        if (status != null && !status.isBlank()) {
            sql.append("AND status = ? ");
            args.add(status.trim().toUpperCase());
        }
        if (sourceType != null && !sourceType.isBlank()) {
            sql.append("AND source_type = ? ");
            args.add(sourceType.trim().toUpperCase());
        }
        sql.append("ORDER BY id DESC LIMIT ? OFFSET ?");
        args.add(Math.max(1, Math.min(size, 100)));
        args.add(Math.max(0, offset));
        return jdbc.query(sql.toString(), MAPPER, args.toArray());
    }

    public long count(String status, String sourceType) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM dead_letter_event WHERE 1=1 ");
        java.util.ArrayList<Object> args = new java.util.ArrayList<>();
        if (status != null && !status.isBlank()) {
            sql.append("AND status = ? ");
            args.add(status.trim().toUpperCase());
        }
        if (sourceType != null && !sourceType.isBlank()) {
            sql.append("AND source_type = ? ");
            args.add(sourceType.trim().toUpperCase());
        }
        Long value = jdbc.queryForObject(sql.toString(), Long.class, args.toArray());
        return value == null ? 0 : value;
    }

    public long countOpen() {
        Long value = jdbc.queryForObject(
                "SELECT COUNT(*) FROM dead_letter_event WHERE status IN ('OPEN','REPLAYED')", Long.class);
        return value == null ? 0 : value;
    }

    public FailureEvent findById(long id) {
        List<FailureEvent> rows = jdbc.query(
                "SELECT " + COLUMNS + " FROM dead_letter_event WHERE id = ?", MAPPER, id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public int markReplayed(long id, String result) {
        return jdbc.update("UPDATE dead_letter_event SET status = 'REPLAYED', replay_count = replay_count + 1, " +
                        "last_replayed_at = NOW(3), last_replay_result = ?, updated_at = NOW(3) " +
                        "WHERE id = ? AND status IN ('OPEN','REPLAYED')",
                result, id);
    }

    public int markResolved(long id, String detail) {
        return jdbc.update("UPDATE dead_letter_event SET status = 'RESOLVED', last_replay_result = ?, " +
                        "updated_at = NOW(3) WHERE id = ? AND status IN ('OPEN','REPLAYED')",
                truncate(detail, 64), id);
    }

    /** Outbox 重放投递成功后自动收口对应死信记录，避免监控长期停留在 REPLAYED 假告警。 */
    public int markResolvedByOutboxEventId(String eventId, String detail) {
        return jdbc.update("UPDATE dead_letter_event SET status = 'RESOLVED', last_replay_result = ?, " +
                        "updated_at = NOW(3) WHERE source_type = 'OUTBOX' AND source_ref = ? " +
                        "AND status IN ('OPEN','REPLAYED')",
                truncate(detail, 64), eventId);
    }

    public int markIgnored(long id, String detail) {
        return jdbc.update("UPDATE dead_letter_event SET status = 'IGNORED', last_replay_result = ?, " +
                        "updated_at = NOW(3) WHERE id = ? AND status = 'OPEN'",
                truncate(detail, 64), id);
    }

    public boolean auditExists(String requestId) {
        Long value = jdbc.queryForObject(
                "SELECT COUNT(*) FROM dead_letter_replay_audit WHERE request_id = ?", Long.class, requestId);
        return value != null && value > 0;
    }

    public void insertAudit(long failureId, long operatorId, String requestId, String result, String detail) {
        jdbc.update("INSERT INTO dead_letter_replay_audit " +
                        "(failure_id, operator_id, request_id, result, detail) VALUES (?, ?, ?, ?, ?)",
                failureId, operatorId, requestId, result, truncate(detail, 1024));
    }

    public List<ReplayAudit> listAudits(long failureId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        return jdbc.query("SELECT id, failure_id, operator_id, request_id, result, detail, created_at " +
                        "FROM dead_letter_replay_audit WHERE failure_id = ? ORDER BY id DESC LIMIT ?",
                (rs, i) -> new ReplayAudit(
                        rs.getLong("id"), rs.getLong("failure_id"), rs.getLong("operator_id"),
                        rs.getString("request_id"), rs.getString("result"), rs.getString("detail"),
                        toLocal(rs.getTimestamp("created_at"))),
                failureId, safeLimit);
    }

    public Map<String, String> latestAudit(long failureId) {
        List<ReplayAudit> rows = listAudits(failureId, 1);
        if (rows.isEmpty()) {
            return Map.of();
        }
        ReplayAudit a = rows.getFirst();
        return Map.of("requestId", a.requestId(), "result", a.result(),
                "operatorId", String.valueOf(a.operatorId()),
                "detail", a.detail() == null ? "" : a.detail());
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }
}
