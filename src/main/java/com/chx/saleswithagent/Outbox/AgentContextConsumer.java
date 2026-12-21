package com.chx.saleswithagent.Outbox;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AI 上下文预热消费者：订单提交/取消后，预计算用户最近订单摘要，写入 agent_user_context。
 *
 * 这里只做“数据预热”，不调 LLM/Embedding：
 * 客服聊天时可以直接读缓存，失败再回退到实时查询；真正的向量化可以后续在 Python 侧补齐。
 */
@Component
@Slf4j
public class AgentContextConsumer implements OutboxConsumer {

    private static final String NAME = "agent-context-warmup";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ConsumeLog consumeLog;

    public AgentContextConsumer(JdbcTemplate jdbc, ObjectMapper objectMapper, ConsumeLog consumeLog) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.consumeLog = consumeLog;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Set<String> eventTypes() {
        return Set.of(OutboxEventTypes.ORDER_CREATED, OutboxEventTypes.ORDER_CANCELED,
                OutboxEventTypes.ORDER_PAID, OutboxEventTypes.ORDER_REFUNDED);
    }

    @Override
    @Transactional
    public void consume(OutboxEvent event) throws Exception {
        if (!consumeLog.markOnce(event.getEventId(), NAME)) {
            return;
        }

        JsonNode payload = objectMapper.readTree(event.getPayload());
        long userId = payload.path("userId").asLong();

        List<Map<String, Object>> recentOrders = jdbc.query(
                "SELECT order_no, status, pay_amount, created_at FROM orders " +
                        "WHERE user_id = ? ORDER BY id DESC LIMIT 5",
                (rs, i) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("orderNo", rs.getString("order_no"));
                    row.put("status", rs.getString("status"));
                    row.put("payAmount", rs.getBigDecimal("pay_amount"));
                    row.put("createdAt", rs.getTimestamp("created_at") == null
                            ? null : rs.getTimestamp("created_at").toLocalDateTime().toString());
                    return row;
                },
                userId);

        Map<String, Object> context = new LinkedHashMap<>();
        context.put("userId", userId);
        context.put("recentOrders", new ArrayList<>(recentOrders));
        context.put("updatedAt", LocalDateTime.now().toString());

        jdbc.update(
                "INSERT INTO agent_user_context (user_id, context_json) VALUES (?, CAST(? AS JSON)) " +
                        "ON DUPLICATE KEY UPDATE context_json = VALUES(context_json)",
                userId, objectMapper.writeValueAsString(context));
        log.info("agent context warmed userId={} orders={}", userId, recentOrders.size());
    }
}
