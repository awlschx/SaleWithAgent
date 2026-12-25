package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.Outbox.KafkaEventHeaders;
import com.chx.saleswithagent.Outbox.OutboxConsumer;
import com.chx.saleswithagent.Outbox.OutboxEvent;
import com.chx.saleswithagent.Outbox.OutboxRepository;
import com.chx.saleswithagent.Repository.FailureEventRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Service.FailureRecoveryService;
import com.chx.saleswithagent.VO.FailureEventVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 失败事件闭环：
 * - 查询统一 dead_letter_event（Outbox FAILED / Kafka DLT）；
 * - 一致性校验：结合 consume_log 的已消费消费者集合 + outbox 状态 + 业务主数据存在性；
 * - 人工重放：Outbox FAILED 回到 NEW 由 relay 重投；DLT 重新发布到原始 topic；
 * - 所有重放写 dead_letter_replay_audit，request_id 幂等防重复点击。
 */
@Service
@Slf4j
public class FailureRecoveryServiceImpl implements FailureRecoveryService {

    @Resource
    private FailureEventRepository failureEventRepository;
    @Resource
    private OutboxRepository outboxRepository;
    @Resource
    private JdbcTemplate jdbc;
    @Resource
    private ObjectMapper objectMapper;
    @Resource
    private List<OutboxConsumer> consumers;
    @Resource
    private ObjectProvider<KafkaTemplate<String, String>> kafkaTemplateProvider;

    @Value("${app.kafka.order-topic:order-events}")
    private String orderTopic;
    @Value("${app.kafka.profile-topic:user-behavior-events}")
    private String profileTopic;
    @Value("${app.seckill.qualified-topic:seckill.qualified.v1}")
    private String seckillTopic;
    @Value("${app.kafka.dlt-topic:order-events.DLT}")
    private String orderDltTopic;
    @Value("${app.kafka.profile-dlt-topic:user-behavior-events.DLT}")
    private String profileDltTopic;
    @Value("${app.seckill.qualified-dlt-topic:seckill.qualified.dlq.v1}")
    private String seckillDltTopic;
    @Value("${app.outbox.publish-timeout-seconds:10}")
    private long publishTimeoutSeconds = 10;

    @Override
    public PageResult<FailureEventVO> list(String status, String sourceType, int page, int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size, 100));
        List<FailureEventRepository.FailureEvent> rows = failureEventRepository.list(
                status, sourceType, (safePage - 1) * safeSize, safeSize);
        long total = failureEventRepository.count(status, sourceType);
        List<FailureEventVO> items = rows.stream().map(this::toVo).toList();
        return PageResult.of(items, total, safePage, safeSize);
    }

    @Override
    public FailureEventVO replay(long failureId, long operatorId, String requestId) {
        FailureEventRepository.FailureEvent failure = requireFailure(failureId);
        String safeRequestId = requestId == null || requestId.isBlank()
                ? "failure-replay-" + UUID.randomUUID() : requestId.trim();
        if (safeRequestId.length() > 128) {
            throw new BizException(ErrorCode.COMMON_ERROR, "requestId 过长");
        }
        if (failureEventRepository.auditExists(safeRequestId)) {
            log.info("死信重放幂等命中 failureId={} requestId={}", failureId, safeRequestId);
            return toVo(requireFailure(failureId));
        }
        if (!"OPEN".equals(failure.status()) && !"REPLAYED".equals(failure.status())) {
            throw new BizException(ErrorCode.COMMON_ERROR, "当前失败事件状态不可重放: " + failure.status());
        }
        if ("OUTBOX".equals(failure.sourceType())) {
            return replayOutbox(failure, operatorId, safeRequestId);
        }
        if ("KAFKA_DLT".equals(failure.sourceType())) {
            return replayKafkaDlt(failure, operatorId, safeRequestId);
        }
        throw new BizException(ErrorCode.COMMON_ERROR, "不支持的失败事件来源: " + failure.sourceType());
    }

    private FailureEventVO replayOutbox(FailureEventRepository.FailureEvent failure,
                                        long operatorId, String requestId) {
        OutboxEvent event = outboxRepository.findByEventId(failure.eventId());
        if (event == null) {
            safeAudit(failure.id(), operatorId, requestId, "FAILED", "outbox event not found");
            throw new BizException(ErrorCode.COMMON_ERROR, "Outbox 事件不存在，无法重放");
        }
        if (OutboxRepository.STATUS_SENT == event.getStatus()) {
            failureEventRepository.markResolved(failure.id(), "ALREADY_SENT");
            safeAudit(failure.id(), operatorId, requestId, "ALREADY_PROCESSED", "outbox status SENT");
            return toVo(requireFailure(failure.id()));
        }
        if (event.getStatus() == OutboxRepository.STATUS_NEW
                || event.getStatus() == OutboxRepository.STATUS_PROCESSING) {
            safeAudit(failure.id(), operatorId, requestId, "ALREADY_PROCESSED",
                    "outbox is already queued/processing");
            return toVo(requireFailure(failure.id()));
        }
        int rows;
        try {
            rows = outboxRepository.requeueFailedByEventId(failure.eventId());
        } catch (Exception e) {
            safeAudit(failure.id(), operatorId, requestId, "FAILED", e.toString());
            throw e;
        }
        if (rows != 1) {
            safeAudit(failure.id(), operatorId, requestId, "FAILED", "outbox state changed");
            throw new BizException(ErrorCode.COMMON_ERROR, "Outbox 状态已变化，请刷新后重试");
        }
        failureEventRepository.markReplayed(failure.id(), "OUTBOX_REQUEUED");
        safeAudit(failure.id(), operatorId, requestId, "SUCCEEDED", "outbox requeued to NEW");
        log.info("死信重放 Outbox 入队 failureId={} eventId={} operatorId={} requestId={}",
                failure.id(), failure.eventId(), operatorId, requestId);
        return toVo(requireFailure(failure.id()));
    }

    private FailureEventVO replayKafkaDlt(FailureEventRepository.FailureEvent failure,
                                          long operatorId, String requestId) {
        KafkaTemplate<String, String> kafkaTemplate = kafkaTemplateProvider.getIfAvailable();
        if (kafkaTemplate == null) {
            safeAudit(failure.id(), operatorId, requestId, "FAILED", "kafka template unavailable");
            throw new BizException(ErrorCode.COMMON_ERROR, "当前不是 Kafka 模式，无法重放 Kafka DLT");
        }
        String targetTopic = resolveOriginalTopic(failure);
        if (targetTopic == null || targetTopic.isBlank()) {
            safeAudit(failure.id(), operatorId, requestId, "FAILED", "original topic unknown");
            throw new BizException(ErrorCode.COMMON_ERROR, "无法确定原始 topic，拒绝重放");
        }
        try {
            ProducerRecord<String, String> record = new ProducerRecord<>(
                    targetTopic, failure.messageKey(), failure.payload());
            if (failure.eventId() != null) {
                record.headers().add(KafkaEventHeaders.EVENT_ID,
                        failure.eventId().getBytes(StandardCharsets.UTF_8));
            }
            if (failure.eventType() != null) {
                record.headers().add(KafkaEventHeaders.EVENT_TYPE,
                        failure.eventType().getBytes(StandardCharsets.UTF_8));
            }
            if (failure.traceId() != null) {
                record.headers().add(KafkaEventHeaders.TRACE_ID,
                        failure.traceId().getBytes(StandardCharsets.UTF_8));
            }
            kafkaTemplate.send(record).get(publishTimeoutSeconds, TimeUnit.SECONDS);
            failureEventRepository.markReplayed(failure.id(), "KAFKA_REPUBLISHED");
            safeAudit(failure.id(), operatorId, requestId, "SUCCEEDED", "republished to " + targetTopic);
            log.info("死信重放 Kafka 发布成功 failureId={} topic={} operatorId={} requestId={}",
                    failure.id(), targetTopic, operatorId, requestId);
            return toVo(requireFailure(failure.id()));
        } catch (Exception e) {
            safeAudit(failure.id(), operatorId, requestId, "FAILED", e.toString());
            log.error("死信重放 Kafka 发布失败 failureId={} topic={}", failure.id(), targetTopic, e);
            throw new BizException(ErrorCode.COMMON_ERROR, "重放发布失败，请检查 Kafka 后重试");
        }
    }

    private String resolveOriginalTopic(FailureEventRepository.FailureEvent failure) {
        if (failure.originalTopic() != null && !failure.originalTopic().isBlank()) {
            return failure.originalTopic();
        }
        String topic = failure.topic();
        if (topic == null) {
            return null;
        }
        if (orderDltTopic.equals(topic)) {
            return orderTopic;
        }
        if (profileDltTopic.equals(topic)) {
            return profileTopic;
        }
        if (seckillDltTopic.equals(topic)) {
            return seckillTopic;
        }
        return topic.endsWith(".DLT") ? topic.substring(0, topic.length() - 4) : null;
    }

    @Override
    public FailureEventVO consistency(long failureId) {
        FailureEventRepository.FailureEvent failure = requireFailure(failureId);
        FailureEventVO vo = toVo(failure);
        Map<String, Object> detail = new LinkedHashMap<>();
        String verdict = "UNKNOWN";
        try {
            JsonNode payload = failure.payload() == null || failure.payload().isBlank()
                    ? null : objectMapper.readTree(failure.payload());
            if ("OUTBOX".equals(failure.sourceType())) {
                OutboxEvent outbox = outboxRepository.findByEventId(failure.eventId());
                detail.put("outboxStatus", outbox == null ? "MISSING" : statusName(outbox.getStatus()));
                detail.put("eventId", failure.eventId());
                String expected = checkConsumers(failure.eventId(), failure.eventType(), detail);
                verdict = outbox != null && outbox.getStatus() == OutboxRepository.STATUS_SENT && "OK".equals(expected)
                        ? "CONSISTENT" : "INCONSISTENT";
                if (outbox == null) {
                    detail.put("reason", "outbox event missing");
                } else if (outbox.getStatus() != OutboxRepository.STATUS_SENT) {
                    detail.put("reason", "outbox not SENT");
                } else if (!"OK".equals(expected)) {
                    detail.put("reason", "not all consumers have consume_log");
                }
            } else if ("KAFKA_DLT".equals(failure.sourceType())) {
                if (failure.eventId() == null || failure.eventId().isBlank()) {
                    detail.put("reason", "DLT record has no event_id header");
                } else {
                    String expected = checkConsumers(failure.eventId(), failure.eventType(), detail);
                    verdict = "OK".equals(expected) ? "CONSISTENT" : "INCONSISTENT";
                    if (!"OK".equals(expected)) {
                        detail.put("reason", "not all consumers have consume_log");
                    }
                }
            } else {
                detail.put("reason", "unsupported source type");
            }
            // 业务主数据存在性作为辅证：有 orderNo 的订单事件检查订单行；秒杀事件检查资格行。
            if (payload != null) {
                String orderNo = payload.path("orderNo").asText("");
                if (!orderNo.isBlank()) {
                    Long count = jdbc.queryForObject(
                            "SELECT COUNT(*) FROM orders WHERE order_no = ?", Long.class, orderNo);
                    detail.put("orderNo", orderNo);
                    detail.put("orderExists", count != null && count > 0);
                    if (!Boolean.TRUE.equals(detail.get("orderExists")) && "CONSISTENT".equals(verdict)) {
                        verdict = "INCONSISTENT";
                        detail.put("reason", "order business row missing");
                    }
                }
                String qualificationId = payload.path("qualificationId").asText("");
                if (!qualificationId.isBlank()) {
                    List<String> status = jdbc.query(
                            "SELECT status FROM seckill_qualification WHERE qualification_id = ?",
                            (rs, i) -> rs.getString(1), qualificationId);
                    detail.put("qualificationId", qualificationId);
                    detail.put("qualificationStatus", status.isEmpty() ? "MISSING" : status.getFirst());
                }
            }
        } catch (Exception e) {
            log.warn("失败事件一致性校验异常 failureId={} err={}", failureId, e.toString());
            detail.put("reason", "check exception: " + e.getClass().getSimpleName());
            verdict = "UNKNOWN";
        }
        vo.setConsistencyStatus(verdict);
        vo.setConsistencyDetail(detail);
        return vo;
    }

    private String checkConsumers(String eventId, String eventType, Map<String, Object> detail) {
        if (eventId == null || eventId.isBlank() || eventType == null || eventType.isBlank()) {
            detail.put("expectedConsumers", List.of());
            detail.put("consumedBy", List.of());
            detail.put("missingConsumers", List.of());
            return "UNKNOWN";
        }
        Set<String> expected = new LinkedHashSet<>();
        for (OutboxConsumer consumer : consumers) {
            if (consumer.eventTypes().contains(eventType)) {
                expected.add(consumer.name());
            }
        }
        List<String> consumed = jdbc.query(
                "SELECT consumer_name FROM consume_log WHERE event_id = ? ORDER BY consumer_name",
                (rs, i) -> rs.getString(1), eventId);
        Set<String> consumedSet = new LinkedHashSet<>(consumed);
        List<String> missing = new ArrayList<>(expected);
        missing.removeAll(consumedSet);
        detail.put("expectedConsumers", new ArrayList<>(expected));
        detail.put("consumedBy", consumed);
        detail.put("missingConsumers", missing);
        if (expected.isEmpty()) {
            return "UNKNOWN";
        }
        return missing.isEmpty() ? "OK" : "MISSING";
    }

    @Override
    public List<FailureEventRepository.ReplayAudit> audits(long failureId) {
        requireFailure(failureId);
        return failureEventRepository.listAudits(failureId, 50);
    }

    private FailureEventRepository.FailureEvent requireFailure(long failureId) {
        FailureEventRepository.FailureEvent failure = failureEventRepository.findById(failureId);
        if (failure == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "失败事件不存在");
        }
        return failure;
    }

    private void safeAudit(long failureId, long operatorId, String requestId, String result, String detail) {
        try {
            if (!failureEventRepository.auditExists(requestId)) {
                failureEventRepository.insertAudit(failureId, operatorId, requestId, result, detail);
            }
        } catch (DuplicateKeyException dup) {
            // 并发重复点击：只保留第一条审计，业务结果以当前失败事件状态为准
            log.info("死信重放审计已存在 failureId={} requestId={}", failureId, requestId);
        } catch (Exception e) {
            log.warn("写入死信重放审计失败 failureId={} requestId={} err={}",
                    failureId, requestId, e.toString());
        }
    }

    private FailureEventVO toVo(FailureEventRepository.FailureEvent f) {
        FailureEventVO vo = new FailureEventVO();
        vo.setId(f.id());
        vo.setSourceType(f.sourceType());
        vo.setSourceRef(f.sourceRef());
        vo.setTopic(f.topic());
        vo.setPartitionNo(f.partitionNo());
        vo.setOffsetNo(f.offsetNo());
        vo.setOriginalTopic(f.originalTopic());
        vo.setOriginalPartition(f.originalPartition());
        vo.setOriginalOffset(f.originalOffset());
        vo.setEventId(f.eventId());
        vo.setEventType(f.eventType());
        vo.setAggregateId(f.aggregateId());
        vo.setMessageKey(f.messageKey());
        vo.setPayload(f.payload());
        vo.setErrorMessage(f.errorMessage());
        vo.setTraceId(f.traceId());
        vo.setStatus(f.status());
        vo.setReplayCount(f.replayCount());
        vo.setLastReplayedAt(f.lastReplayedAt());
        vo.setLastReplayResult(f.lastReplayResult());
        vo.setCreatedAt(f.createdAt());
        vo.setUpdatedAt(f.updatedAt());
        vo.setReplayAudit(failureEventRepository.latestAudit(f.id()));
        return vo;
    }

    private String statusName(Integer status) {
        if (status == null) {
            return "UNKNOWN";
        }
        return switch (status) {
            case OutboxRepository.STATUS_NEW -> "NEW";
            case OutboxRepository.STATUS_PROCESSING -> "PROCESSING";
            case OutboxRepository.STATUS_SENT -> "SENT";
            case OutboxRepository.STATUS_FAILED -> "FAILED";
            default -> "UNKNOWN(" + status + ")";
        };
    }
}
