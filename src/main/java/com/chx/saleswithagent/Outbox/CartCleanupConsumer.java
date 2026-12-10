package com.chx.saleswithagent.Outbox;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 清购物车消费者。
 *
 * 订单创建时事件里带的是“下单那一刻命中的 cart_item.id”，而不是 user+product+spec：
 * 如果用户在异步清理前又把同一商品加回购物车，新行 id 不同，不会被误删。
 */
@Component
@Slf4j
public class CartCleanupConsumer implements OutboxConsumer {

    private static final String NAME = "cart-cleanup";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ConsumeLog consumeLog;

    public CartCleanupConsumer(JdbcTemplate jdbc, ObjectMapper objectMapper, ConsumeLog consumeLog) {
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
        return Set.of(OutboxEventTypes.ORDER_CREATED);
    }

    @Override
    @Transactional
    public void consume(OutboxEvent event) throws Exception {
        if (!consumeLog.markOnce(event.getEventId(), NAME)) {
            return;
        }

        JsonNode payload = objectMapper.readTree(event.getPayload());
        long userId = payload.path("userId").asLong();
        JsonNode cartItemIds = payload.path("cartItemIds");
        if (!cartItemIds.isArray() || cartItemIds.size() == 0) {
            return;
        }

        List<Object[]> args = new ArrayList<>(cartItemIds.size());
        for (JsonNode id : cartItemIds) {
            args.add(new Object[]{id.asLong(), userId});
        }
        jdbc.batchUpdate("DELETE FROM cart_items WHERE id = ? AND user_id = ?", args);
        log.info("cart cleaned orderNo={} cartItems={}",
                payload.path("orderNo").asText(), args.size());
    }
}
