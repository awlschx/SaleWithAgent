package com.chx.saleswithagent.Outbox;

import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 画像行为事件发布器：与业务写在同一事务内追加 outbox_event。
 *
 * 只发高信号行为（收藏变化、加购/删除、提交评价、订单事件由订单链路已有发布）；
 * 事务内写入保证“业务成功 = 事件必达”。Kafka 模式下由 relay 投递到画像 topic。
 */
@Component
@Slf4j
public class ProfileEventPublisher {

    @Resource
    private OutboxRepository outboxRepository;
    @Resource
    private ObjectMapper objectMapper;

    @Transactional(propagation = Propagation.MANDATORY)
    public void favoriteChanged(long userId, long productId, boolean favorite) {
        publish(favorite ? OutboxEventTypes.USER_FAVORITE_ADDED : OutboxEventTypes.USER_FAVORITE_REMOVED,
                userId, productPayload(userId, productId, 1, null));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void cartItemChanged(long userId, long productId, int quantity, boolean added) {
        publish(added ? OutboxEventTypes.USER_CART_ITEM_ADDED : OutboxEventTypes.USER_CART_ITEM_REMOVED,
                userId, productPayload(userId, productId, Math.max(1, quantity), null));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void reviewCreated(long userId, long productId, Long reviewId) {
        publish(OutboxEventTypes.USER_REVIEW_CREATED, userId,
                productPayload(userId, productId, 1, reviewId));
    }

    private Map<String, Object> productPayload(long userId, long productId, int quantity, Long reviewId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("userId", userId);
        payload.put("productId", productId);
        payload.put("quantity", quantity);
        if (reviewId != null) {
            payload.put("reviewId", reviewId);
        }
        payload.put("occurredAt", LocalDateTime.now().toString());
        return payload;
    }

    private void publish(String eventType, long userId, Map<String, Object> payload) {
        try {
            outboxRepository.append(
                    UUID.randomUUID().toString(),
                    OutboxEventTypes.AGGREGATE_USER,
                    String.valueOf(userId),
                    eventType,
                    objectMapper.writeValueAsString(payload),
                    MDC.get("traceId"));
        } catch (Exception e) {
            // 与业务同事务：事件写失败必须抛出让业务回滚，保证画像行为不漏事件
            throw new IllegalStateException("画像行为事件写入失败: " + eventType, e);
        }
    }
}
