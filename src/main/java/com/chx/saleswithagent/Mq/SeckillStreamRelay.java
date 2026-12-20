package com.chx.saleswithagent.Mq;

import com.chx.saleswithagent.Common.SeckillRedisKeys;
import com.chx.saleswithagent.Common.TraceContext;
import com.chx.saleswithagent.Outbox.KafkaEventHeaders;
import com.chx.saleswithagent.Repository.SeckillOrderRepository;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 秒杀 Stream → Kafka 中继。
 *
 * 链路：seckill_accept.lua 原子 XADD 到每个活动商品的 Stream
 *   → 本中继以消费组 relay 读取 / XCLAIM 处理 pending
 *   → 转发 Kafka topic seckill.qualified.v1（key = qualificationId）
 *   → 等 Kafka broker ack 后才 XACK Stream；失败保留 pending，空闲 min-idle 后重领
 *
 * 只在 app.outbox.mode=kafka 时启用（复用 KafkaOutboxConfig 的 KafkaTemplate 与 producer 配置）；
 * 活动商品列表从 seckill_activity_product 发现，避免依赖额外的流目录键。
 * 投递异常（Kafka 失败）不 ack，等待 pending 重试；事件字段非法（毒消息）写入 DLT 后 ack。
 */
@Component
@ConditionalOnProperty(name = "app.outbox.mode", havingValue = "kafka")
@Slf4j
public class SeckillStreamRelay {

    private static final String EVENT_TYPE = "seckill.qualified";

    private final StringRedisTemplate stringRedisTemplate;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final SeckillOrderRepository seckillOrderRepository;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    /** 每个实例使用唯一消费者名，挂掉后其他实例可按 min-idle 认领其 pending */
    private final String consumerName = "seckill-relay-" + UUID.randomUUID();
    private final Set<String> groupReady = ConcurrentHashMap.newKeySet();

    @Value("${app.seckill.relay-group:relay}")
    private String relayGroup;

    @Value("${app.seckill.qualified-topic:seckill.qualified.v1}")
    private String qualifiedTopic;

    @Value("${app.seckill.qualified-dlt-topic:seckill.qualified.dlq.v1}")
    private String dltTopic;

    @Value("${app.seckill.relay-batch-size:100}")
    private int batchSize;

    @Value("${app.seckill.relay-pending-idle-ms:30000}")
    private long pendingIdleMs;

    @Value("${app.outbox.publish-timeout-seconds:10}")
    private long publishTimeoutSeconds;

    public SeckillStreamRelay(StringRedisTemplate stringRedisTemplate,
                              KafkaTemplate<String, String> kafkaTemplate,
                              SeckillOrderRepository seckillOrderRepository,
                              ObjectMapper objectMapper,
                              MeterRegistry meterRegistry) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.kafkaTemplate = kafkaTemplate;
        this.seckillOrderRepository = seckillOrderRepository;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
    }

    @Scheduled(fixedDelayString = "${app.seckill.relay-delay-ms:200}",
            initialDelayString = "${app.seckill.relay-initial-delay-ms:3000}")
    public void relay() {
        List<SeckillOrderRepository.ActivityProductRef> refs;
        try {
            refs = seckillOrderRepository.listActivityProductRefs();
        } catch (Exception e) {
            log.error("seckill stream relay failed to load activity products", e);
            return;
        }
        if (refs.isEmpty()) {
            return;
        }

        StreamOperations<String, String, String> ops = stringRedisTemplate.opsForStream();
        for (SeckillOrderRepository.ActivityProductRef ref : refs) {
            String streamKey = SeckillRedisKeys.stream(ref.activityId(), ref.productId());
            try {
                if (!groupReady.contains(streamKey)) {
                    ensureGroup(streamKey);
                    groupReady.add(streamKey);
                }
                reclaimPending(ops, streamKey);
                readNew(ops, streamKey);
            } catch (Exception e) {
                // 可能是 Redis flush/重建导致消费组丢失：下个 tick 重新 ensureGroup
                groupReady.remove(streamKey);
                log.warn("seckill stream relay failed streamKey={} error={}", streamKey, e.toString());
            }
        }
    }

    private void ensureGroup(String streamKey) {
        try {
            stringRedisTemplate.execute((RedisCallback<String>) connection ->
                    connection.streamCommands().xGroupCreate(
                            streamKey.getBytes(StandardCharsets.UTF_8),
                            relayGroup,
                            ReadOffset.from("0"),
                            true));
        } catch (RuntimeException e) {
            String msg = e.getMessage();
            if (msg != null && msg.contains("BUSYGROUP")) {
                return;
            }
            throw e;
        }
    }

    private void reclaimPending(StreamOperations<String, String, String> ops, String streamKey) {
        PendingMessages pending = ops.pending(
                streamKey, relayGroup, Range.unbounded(), batchSize, Duration.ofMillis(pendingIdleMs));
        if (pending == null || pending.isEmpty()) {
            return;
        }
        List<RecordId> ids = new ArrayList<>();
        for (PendingMessage message : pending) {
            ids.add(message.getId());
        }
        if (ids.isEmpty()) {
            return;
        }
        List<MapRecord<String, String, String>> records = ops.claim(
                streamKey, relayGroup, consumerName, Duration.ofMillis(pendingIdleMs),
                ids.toArray(new RecordId[0]));
        processRecords(ops, streamKey, records);
    }

    private void readNew(StreamOperations<String, String, String> ops, String streamKey) {
        List<MapRecord<String, String, String>> records = ops.read(
                Consumer.from(relayGroup, consumerName),
                StreamReadOptions.empty().count(batchSize),
                StreamOffset.create(streamKey, ReadOffset.lastConsumed()));
        processRecords(ops, streamKey, records);
    }

    private void processRecords(StreamOperations<String, String, String> ops,
                                String streamKey,
                                List<MapRecord<String, String, String>> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        for (MapRecord<String, String, String> record : records) {
            Map<String, String> fields = record.getValue();
            String traceId = fields == null ? null : fields.get("traceId");
            try (TraceContext.Scope ignored = TraceContext.withTraceId(traceId)) {
                String qualificationId = fields == null ? null : fields.get("qualificationId");
                try {
                    String payload = toEventPayload(fields);
                    String key = qualificationId == null ? record.getId().getValue() : qualificationId;
                    sendToKafka(key, payload, traceId);
                    ops.acknowledge(streamKey, relayGroup, record.getId());
                    meterRegistry.counter("seckill.relay.forwarded").increment();
                } catch (IllegalArgumentException poison) {
                    // 字段缺失/非法：不反复卡住整个消费组，写 DLT 后 ack
                    log.error("秒杀 Stream 事件非法，转 DLT streamKey={} recordId={} error={}",
                            streamKey, record.getId().getValue(), poison.getMessage());
                    try {
                        publishPoisonToDlt(streamKey, record, poison.getMessage(), traceId);
                        ops.acknowledge(streamKey, relayGroup, record.getId());
                        meterRegistry.counter("seckill.relay.dlt").increment();
                    } catch (Exception dltError) {
                        meterRegistry.counter("seckill.relay.failed").increment();
                        log.error("秒杀 Stream 非法事件投递 DLT 失败，保留 pending streamKey={} recordId={}",
                                streamKey, record.getId().getValue(), dltError);
                        return;
                    }
                } catch (Exception kafkaError) {
                    // Kafka 投递失败：不 ack，保留 pending，等待 min-idle 后重领
                    meterRegistry.counter("seckill.relay.failed").increment();
                    log.error("秒杀 Stream 事件转发 Kafka 失败，保留 pending streamKey={} recordId={}",
                            streamKey, record.getId().getValue(), kafkaError);
                    return;
                }
            }
        }
    }

    private String toEventPayload(Map<String, String> fields) {
        if (fields == null || fields.isEmpty()) {
            throw new IllegalArgumentException("empty stream fields");
        }
        String qualificationId = required(fields, "qualificationId");
        long activityId = requirePositiveLong(fields, "activityId");
        long productId = requirePositiveLong(fields, "productId");
        long userId = requirePositiveLong(fields, "userId");
        long addressId = requirePositiveLong(fields, "addressId");
        String acceptedAt = fields.getOrDefault("acceptedAt", "");

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("qualificationId", qualificationId);
        event.put("activityId", activityId);
        event.put("productId", productId);
        event.put("userId", userId);
        event.put("acceptedAt", acceptedAt);
        event.put("addressId", addressId);
        return objectMapper.writeValueAsString(event);
    }

    private String required(Map<String, String> fields, String name) {
        String value = fields.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("missing stream field: " + name);
        }
        return value.trim();
    }

    private long requirePositiveLong(Map<String, String> fields, String name) {
        String raw = required(fields, name);
        try {
            long value = Long.parseLong(raw);
            if (value <= 0) {
                throw new IllegalArgumentException("stream field must be positive: " + name);
            }
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("stream field is not a number: " + name);
        }
    }

    private void sendToKafka(String key, String payload, String traceId) throws Exception {
        ProducerRecord<String, String> record = new ProducerRecord<>(qualifiedTopic, key, payload);
        record.headers().add(KafkaEventHeaders.EVENT_ID, key.getBytes(StandardCharsets.UTF_8));
        record.headers().add(KafkaEventHeaders.EVENT_TYPE, EVENT_TYPE.getBytes(StandardCharsets.UTF_8));
        record.headers().add(KafkaEventHeaders.VERSION, KafkaEventHeaders.VERSION_VALUE.getBytes(StandardCharsets.UTF_8));
        if (traceId != null && !traceId.isBlank()) {
            record.headers().add(KafkaEventHeaders.TRACE_ID, traceId.getBytes(StandardCharsets.UTF_8));
        }
        SendResult<String, String> result =
                kafkaTemplate.send(record).get(publishTimeoutSeconds, TimeUnit.SECONDS);
        log.info("seckill qualified forwarded to kafka qualificationId={} partition={} offset={}",
                key, result.getRecordMetadata().partition(), result.getRecordMetadata().offset());
    }

    private void publishPoisonToDlt(String streamKey,
                                    MapRecord<String, String, String> record,
                                    String error,
                                    String traceId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        body.put("streamKey", streamKey);
        body.put("recordId", record.getId().getValue());
        body.put("fields", record.getValue());
        String payload = objectMapper.writeValueAsString(body);

        ProducerRecord<String, String> dltRecord =
                new ProducerRecord<>(dltTopic, record.getId().getValue(), payload);
        dltRecord.headers().add(KafkaEventHeaders.EVENT_TYPE,
                "seckill.qualified.poison".getBytes(StandardCharsets.UTF_8));
        dltRecord.headers().add(KafkaEventHeaders.VERSION,
                KafkaEventHeaders.VERSION_VALUE.getBytes(StandardCharsets.UTF_8));
        if (traceId != null && !traceId.isBlank()) {
            dltRecord.headers().add(KafkaEventHeaders.TRACE_ID, traceId.getBytes(StandardCharsets.UTF_8));
        }
        kafkaTemplate.send(dltRecord).get(publishTimeoutSeconds, TimeUnit.SECONDS);
    }
}
