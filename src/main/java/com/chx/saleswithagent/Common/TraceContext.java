package com.chx.saleswithagent.Common;

import org.slf4j.MDC;

/**
 * traceId 的 MDC 上下文工具。
 *
 * HTTP 入口由 TraceIdFilter 写入；Outbox relay、Kafka listener、消费者在处理事件前
 * 用事件里的 traceId 恢复 MDC，处理完恢复原值，保证异步链路日志也能串起来。
 */
public final class TraceContext {

    public static final String MDC_KEY = "traceId";
    public static final String HEADER = "X-Request-Id";

    private TraceContext() {
    }

    public static Scope withTraceId(String traceId) {
        String previous = MDC.get(MDC_KEY);
        boolean hadPrevious = previous != null;
        if (traceId != null && !traceId.isBlank()) {
            MDC.put(MDC_KEY, traceId);
        }
        return new Scope(hadPrevious, previous);
    }

    public static final class Scope implements AutoCloseable {

        private final boolean hadPrevious;
        private final String previous;

        private Scope(boolean hadPrevious, String previous) {
            this.hadPrevious = hadPrevious;
            this.previous = previous;
        }

        @Override
        public void close() {
            if (hadPrevious) {
                MDC.put(MDC_KEY, previous);
            } else {
                MDC.remove(MDC_KEY);
            }
        }
    }
}
