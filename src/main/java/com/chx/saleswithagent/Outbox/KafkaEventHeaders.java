package com.chx.saleswithagent.Outbox;

/**
 * Kafka 消息头约定。event_id 是消费者幂等键，event_type 决定分发，trace_id 用于排障。
 */
public final class KafkaEventHeaders {

    private KafkaEventHeaders() {
    }

    public static final String EVENT_ID = "event_id";
    public static final String EVENT_TYPE = "event_type";
    public static final String TRACE_ID = "trace_id";
    public static final String VERSION = "version";
    public static final String VERSION_VALUE = "1";
}
