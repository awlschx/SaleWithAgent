package com.chx.saleswithagent.Outbox;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Set;

/**
 * 订单通知消费者：订单提交/取消时写一条站内信。
 *
 * 真实项目里这里可能调短信/推送服务；关键不是“怎么写通知”，
 * 而是“通知失败不能影响下单”，并且重试不能发两条。
 */
@Component
@Slf4j
public class NotificationConsumer implements OutboxConsumer {

    private static final String NAME = "order-notification";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ConsumeLog consumeLog;

    public NotificationConsumer(JdbcTemplate jdbc, ObjectMapper objectMapper, ConsumeLog consumeLog) {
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
        return Set.of(OutboxEventTypes.ORDER_CREATED, OutboxEventTypes.ORDER_CANCELED);
    }

    @Override
    @Transactional
    public void consume(OutboxEvent event) throws Exception {
        if (!consumeLog.markOnce(event.getEventId(), NAME)) {
            return;
        }

        JsonNode payload = objectMapper.readTree(event.getPayload());
        long userId = payload.path("userId").asLong();
        String orderNo = payload.path("orderNo").asText();
        boolean created = OutboxEventTypes.ORDER_CREATED.equals(event.getEventType());

        String type = created ? "ORDER_CREATED" : "ORDER_CANCELED";
        String title = created ? "订单已提交" : "订单已取消";
        String content = created
                ? "订单 " + orderNo + " 已提交，等待发货"
                : "订单 " + orderNo + " 已取消，如有疑问请联系客服";

        jdbc.update(
                "INSERT INTO user_notifications (user_id, type, title, content, order_no, event_id) " +
                        "VALUES (?, ?, ?, ?, ?, ?)",
                userId, type, title, content, orderNo, event.getEventId());
        log.info("notification written userId={} orderNo={} type={}", userId, orderNo, type);
    }
}
