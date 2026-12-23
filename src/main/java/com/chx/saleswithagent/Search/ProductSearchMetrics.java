package com.chx.saleswithagent.Search;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 商品搜索可观测指标：
 * - product.search.requests{mode=es|mysql_fallback,outcome=success|error}
 * - product.search.latency{mode=...}
 * - product.index.operations{action=sync|rebuild,outcome=success|error}
 * - product.index.documents{action=...}
 */
@Component
public class ProductSearchMetrics {

    private final MeterRegistry registry;

    public ProductSearchMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void search(String mode, String outcome, long durationMs) {
        registry.counter("product.search.requests", "mode", mode, "outcome", outcome).increment();
        registry.timer("product.search.latency", "mode", mode)
                .record(Duration.ofMillis(Math.max(0, durationMs)));
    }

    public void index(String action, String outcome, int documents) {
        registry.counter("product.index.operations", "action", action, "outcome", outcome).increment();
        if (documents > 0) {
            registry.counter("product.index.documents", "action", action).increment(documents);
        }
    }
}
