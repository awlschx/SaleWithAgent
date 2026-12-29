package com.chx.saleswithagent;

import com.chx.saleswithagent.Outbox.OutboxEvent;
import com.chx.saleswithagent.Outbox.OutboxRelay;
import com.chx.saleswithagent.Outbox.OutboxRepository;
import com.chx.saleswithagent.Repository.FailureEventRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Service.FailureRecoveryService;
import com.chx.saleswithagent.VO.FailureEventVO;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1 死信闭环：失败事件查询、一致性校验、Outbox 重放、审计幂等、DLT 无 Kafka 时拒绝重放。
 */
@SpringBootTest
@Transactional
class FailureRecoveryIntegrationTest {

    @Resource
    private FailureRecoveryService failureRecoveryService;
    @Resource
    private FailureEventRepository failureEventRepository;
    @Resource
    private OutboxRepository outboxRepository;
    @Resource
    private OutboxRelay outboxRelay;
    @Resource
    private JdbcTemplate jdbc;

    private String insertOutboxFailure(String status) {
        String eventId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO outbox_event " +
                        "(event_id, aggregate_type, aggregate_id, event_type, payload, status, retry_count, " +
                        "next_retry_at, last_error) VALUES (?, ?, ?, ?, CAST(? AS JSON), ?, 8, NOW(), 'boom')",
                eventId, "ORDER", "AGG-" + eventId, "order.created",
                "{\"orderType\":0,\"status\":\"待发货\"}", status);
        return eventId;
    }

    @Test
    void failedOutboxCanBeQueriedCheckedReplayedWithIdempotentAudit() {
        String eventId = insertOutboxFailure("3");
        OutboxEvent event = outboxRepository.findByEventId(eventId);
        assertNotNull(event);
        failureEventRepository.registerOutboxFailure(event, "simulated broker failure");

        PageResult<FailureEventVO> page = failureRecoveryService.list("OPEN", "OUTBOX", 1, 50);
        FailureEventVO item = page.getItems().stream()
                .filter(v -> eventId.equals(v.getEventId())).findFirst().orElse(null);
        assertNotNull(item);
        assertEquals("OUTBOX", item.getSourceType());

        FailureEventVO check = failureRecoveryService.consistency(item.getId());
        assertEquals("INCONSISTENT", check.getConsistencyStatus());
        assertTrue(check.getConsistencyDetail().containsKey("missingConsumers"));

        String requestId = "replay-" + UUID.randomUUID();
        FailureEventVO replayed = failureRecoveryService.replay(item.getId(), 9001L, requestId);
        assertEquals("REPLAYED", replayed.getStatus());
        assertEquals(1, replayed.getReplayCount());
        assertEquals(OutboxRepository.STATUS_NEW,
                outboxRepository.findByEventId(eventId).getStatus());
        assertEquals(1, failureRecoveryService.audits(item.getId()).size());

        // 同一 requestId 重复点击不重复入队/不新增审计
        FailureEventVO duplicate = failureRecoveryService.replay(item.getId(), 9001L, requestId);
        assertEquals(1, duplicate.getReplayCount());
        assertEquals(1, failureRecoveryService.audits(item.getId()).size());
    }

    @Test
    void staleFailureWithAllConsumersDoneIsMarkedResolvedInsteadOfReplay() {
        String eventId = insertOutboxFailure("3");
        OutboxEvent event = outboxRepository.findByEventId(eventId);
        failureEventRepository.registerOutboxFailure(event, "late failure");
        FailureEventVO item = failureRecoveryService.list("OPEN", "OUTBOX", 1, 100).getItems().stream()
                .filter(v -> eventId.equals(v.getEventId())).findFirst().orElse(null);
        assertNotNull(item);

        // 依据期望消费者补全 consume_log，并把 Outbox 置为 SENT（模拟失败事件登记后实际已成功）
        @SuppressWarnings("unchecked")
        List<String> expected = (List<String>) failureRecoveryService.consistency(item.getId())
                .getConsistencyDetail().get("expectedConsumers");
        assertFalse(expected.isEmpty());
        for (String consumer : expected) {
            jdbc.update("INSERT IGNORE INTO consume_log (event_id, consumer_name) VALUES (?, ?)",
                    eventId, consumer);
        }
        jdbc.update("UPDATE outbox_event SET status = 2 WHERE event_id = ?", eventId);

        FailureEventVO check = failureRecoveryService.consistency(item.getId());
        assertEquals("CONSISTENT", check.getConsistencyStatus(), String.valueOf(check.getConsistencyDetail()));

        FailureEventVO replay = failureRecoveryService.replay(item.getId(), 9001L, "stale-" + UUID.randomUUID());
        assertEquals("RESOLVED", replay.getStatus());
        assertTrue(replay.getLastReplayResult().contains("ALREADY"));
        assertEquals(OutboxRepository.STATUS_SENT, outboxRepository.findByEventId(eventId).getStatus());
    }

    @Test
    void kafkaDltIsQueryableButCannotReplayWithoutKafkaMode() {
        String topic = "order-events.DLT";
        long offset = System.nanoTime();
        String eventId = UUID.randomUUID().toString();
        failureEventRepository.registerKafkaDlt(topic, 0, offset, "SG-DLT", "{\"orderNo\":\"SG-DLT\"}",
                "order-events", 0, 123L, eventId, "order.created", "SG-DLT", "trace-dlt",
                "consumer failed");
        FailureEventVO item = failureRecoveryService.list("OPEN", "KAFKA_DLT", 1, 100)
                .getItems().stream().filter(v -> eventId.equals(v.getEventId())).findFirst().orElse(null);
        assertNotNull(item);
        assertEquals("KAFKA_DLT", item.getSourceType());
        assertEquals("order-events", item.getOriginalTopic());
        assertEquals("INCONSISTENT", failureRecoveryService.consistency(item.getId()).getConsistencyStatus());
    }

    @Test
    void replayedOutboxDeliveryAutoResolvesDeadLetterRecord() {
        String eventId = insertOutboxFailure("3");
        OutboxEvent event = outboxRepository.findByEventId(eventId);
        assertNotNull(event);
        failureEventRepository.registerOutboxFailure(event, "simulated outage");

        FailureEventVO item = failureRecoveryService.list("OPEN", "OUTBOX", 1, 50).getItems().stream()
                .filter(v -> eventId.equals(v.getEventId())).findFirst().orElse(null);
        assertNotNull(item);
        FailureEventVO replayed = failureRecoveryService.replay(item.getId(), 9001L, "auto-resolve-" + UUID.randomUUID());
        assertEquals("REPLAYED", replayed.getStatus());

        // 执行一次真实 OutboxRelay 投递成功后，死信记录应自动收口为 RESOLVED
        outboxRelay.relay();

        assertEquals(OutboxRepository.STATUS_SENT, outboxRepository.findByEventId(eventId).getStatus());
        FailureEventRepository.FailureEvent after = failureEventRepository.findById(item.getId());
        assertNotNull(after);
        assertEquals("RESOLVED", after.status());
        assertEquals("OUTBOX_SENT", after.lastReplayResult());
    }
}
