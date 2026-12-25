package com.chx.saleswithagent;

import com.chx.saleswithagent.Outbox.OutboxEvent;
import com.chx.saleswithagent.Outbox.OutboxRepository;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** P0 Outbox 租约安全：过期 worker 不能用旧令牌改写新持有者状态。 */
@SpringBootTest
@Transactional
class OutboxLeaseIntegrationTest {

    @Resource
    private OutboxRepository outboxRepository;
    @Resource
    private JdbcTemplate jdbc;

    @Test
    void staleLeaseTokenCannotRenewOrOverwriteOutboxState() {
        String eventId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO outbox_event " +
                        "(event_id, aggregate_type, aggregate_id, event_type, payload, status, next_retry_at, " +
                        "locked_until, lease_token) VALUES (?, ?, ?, ?, CAST(? AS JSON), 1, NOW(), " +
                        "DATE_ADD(NOW(), INTERVAL 60 SECOND), ?)",
                eventId, "ORDER", "SG-LEASE-TEST", "order.created",
                "{\"orderNo\":\"SG-LEASE-TEST\"}", "old-token");
        Long id = jdbc.queryForObject(
                "SELECT id FROM outbox_event WHERE event_id = ?", Long.class, eventId);
        assertNotNull(id);

        // 旧令牌已失效（例如被其他实例接管后），不能续租、发送、重试或失败
        assertEquals(0, outboxRepository.renewLease(List.of(id), "new-token", 60));
        assertEquals(0, outboxRepository.markSent(id, "new-token"));
        assertEquals(0, outboxRepository.markRetry(id, "new-token", 1, 10, "err"));
        assertEquals(0, outboxRepository.markFailed(id, "new-token", "err"));

        // 同一持有者令牌可以续租并完成状态更新
        assertEquals(1, outboxRepository.renewLease(List.of(id), "old-token", 60));
        assertEquals(1, outboxRepository.markSent(id, "old-token"));
        OutboxEvent stored = outboxRepository.findByEventId(eventId);
        assertEquals(OutboxRepository.STATUS_SENT, stored.getStatus());
        assertEquals(null, stored.getLeaseToken());
    }

    @Test
    void claimBatchAssignsLeaseTokenAndRenewsRemainingEvents() {
        String eventId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO outbox_event " +
                        "(event_id, aggregate_type, aggregate_id, event_type, payload, status, next_retry_at) " +
                        "VALUES (?, ?, ?, ?, CAST(? AS JSON), 0, NOW())",
                eventId, "ORDER", "SG-CLAIM-TEST", "order.created",
                "{\"orderNo\":\"SG-CLAIM-TEST\"}");
        var claimed = outboxRepository.claimBatch(50, 60).stream()
                .filter(e -> eventId.equals(e.getEventId())).findFirst().orElse(null);
        org.junit.jupiter.api.Assertions.assertNotNull(claimed);
        org.junit.jupiter.api.Assertions.assertNotNull(claimed.getLeaseToken());
        assertEquals(1, outboxRepository.renewLease(List.of(claimed.getId()), claimed.getLeaseToken(), 60));
        assertEquals(1, outboxRepository.markSent(claimed.getId(), claimed.getLeaseToken()));
    }

    @Test
    void failedEventCanBeRequeuedByEventId() {
        String eventId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO outbox_event " +
                        "(event_id, aggregate_type, aggregate_id, event_type, payload, status, retry_count, " +
                        "next_retry_at, last_error) VALUES (?, ?, ?, ?, CAST(? AS JSON), 3, 8, NOW(), 'boom')",
                eventId, "ORDER", "SG-REQUEUE-TEST", "order.created",
                "{\"orderNo\":\"SG-REQUEUE-TEST\"}");
        assertEquals(1, outboxRepository.requeueFailedByEventId(eventId));
        OutboxEvent stored = outboxRepository.findByEventId(eventId);
        assertEquals(OutboxRepository.STATUS_NEW, stored.getStatus());
        assertEquals(0, stored.getRetryCount());
        assertEquals(null, stored.getLastError());
    }
}
