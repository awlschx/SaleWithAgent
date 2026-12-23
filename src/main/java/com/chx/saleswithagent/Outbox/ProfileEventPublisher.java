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

    @Transactional(propagation = Propagation.MANDATORY)
    public void cartItemUpdated(long userId, long productId, int deltaQuantity) {
        Map<String, Object> payload = productPayload(userId, productId, 1, null);
        payload.remove("quantity");
        payload.put("deltaQuantity", deltaQuantity);
        publish(OutboxEventTypes.USER_CART_ITEM_UPDATED, userId, payload);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void afterSaleApplied(long userId, String afterSaleType) {
        publish(OutboxEventTypes.USER_AFTER_SALE_APPLIED, userId, afterSalePayload(userId, afterSaleType));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void afterSaleCanceled(long userId, String afterSaleType) {
        publish(OutboxEventTypes.USER_AFTER_SALE_CANCELED, userId, afterSalePayload(userId, afterSaleType));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void afterSaleReturnSubmitted(long userId, String afterSaleType) {
        publish(OutboxEventTypes.USER_AFTER_SALE_RETURN_SUBMITTED, userId,
                afterSalePayload(userId, afterSaleType));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void couponClaimed(long userId, long templateId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("userId", userId);
        payload.put("templateId", templateId);
        payload.put("occurredAt", LocalDateTime.now().toString());
        publish(OutboxEventTypes.USER_COUPON_CLAIMED, userId, payload);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void addressChanged(long userId, String action) {
        if (action == null || action.isBlank()) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("userId", userId);
        payload.put("action", action);
        payload.put("occurredAt", LocalDateTime.now().toString());
        String eventType = switch (action) {
            case "created" -> OutboxEventTypes.USER_ADDRESS_CREATED;
            case "updated" -> OutboxEventTypes.USER_ADDRESS_UPDATED;
            case "deleted" -> OutboxEventTypes.USER_ADDRESS_DELETED;
            case "set_default" -> OutboxEventTypes.USER_ADDRESS_SET_DEFAULT;
            default -> null;
        };
        if (eventType != null) {
            publish(eventType, userId, payload);
        }
    }

    private Map<String, Object> afterSalePayload(long userId, String afterSaleType) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("userId", userId);
        payload.put("afterSaleType", afterSaleType == null ? "UNKNOWN" : afterSaleType);
        payload.put("occurredAt", LocalDateTime.now().toString());
        return payload;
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
