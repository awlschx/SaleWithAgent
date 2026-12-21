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
        String orderNo = payload.path("orderNo").asText();
        String eventType = event.getEventType();
        boolean seckillPending = payload.path("orderType").asInt(0) == 1
                && "待支付".equals(payload.path("status").asText(""));

        String type;
        String title;
        String content;
        if (OutboxEventTypes.ORDER_CREATED.equals(eventType)) {
            type = "ORDER_CREATED";
            title = "订单已提交";
            content = seckillPending
                    ? "秒杀订单 " + orderNo + " 已提交，请在 15 分钟内确认支付"
                    : "订单 " + orderNo + " 已提交，等待发货";
        } else if (OutboxEventTypes.ORDER_PAID.equals(eventType)) {
            type = "ORDER_PAID";
            title = "支付成功";
            content = "订单 " + orderNo + " 支付成功，等待发货";
        } else if (OutboxEventTypes.ORDER_REFUNDED.equals(eventType)) {
            type = "ORDER_REFUNDED";
            title = "订单已退款";
            content = "订单 " + orderNo + " 已退款，退款将原路退回支付账户";
        } else {
            type = "ORDER_CANCELED";
            title = "订单已取消";
            content = "订单 " + orderNo + " 已取消，如有疑问请联系客服";
        }

        jdbc.update(
                "INSERT INTO user_notifications (user_id, type, title, content, order_no, event_id) " +
                        "VALUES (?, ?, ?, ?, ?, ?)",
                userId, type, title, content, orderNo, event.getEventId());
        log.info("notification written userId={} orderNo={} type={}", userId, orderNo, type);
    }
}
