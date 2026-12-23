package com.chx.saleswithagent.Outbox;

import com.chx.saleswithagent.Service.UserProfileService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;

/**
 * 画像行为消费者：消费订单/收藏/加购/评价事件，更新用户行为日统计并重算推断标签。
 *
 * 幂等：consume_log 与行为统计/标签更新在同一事务；至少一次投递时同一 eventId 只处理一次。
 * in-process 模式由 OutboxMessageDispatcher 直接调用；Kafka 模式由 KafkaProfileEventListener 调用。
 */
@Component
@Slf4j
public class ProfileBehaviorConsumer implements OutboxConsumer {

    public static final String NAME = "profile-behavior-v1";

    @Resource
    private ConsumeLog consumeLog;
    @Resource
    private UserProfileService userProfileService;

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Set<String> eventTypes() {
        return Set.of(
                OutboxEventTypes.ORDER_CREATED,
                OutboxEventTypes.ORDER_PAID,
                OutboxEventTypes.USER_FAVORITE_ADDED,
                OutboxEventTypes.USER_FAVORITE_REMOVED,
                OutboxEventTypes.USER_CART_ITEM_ADDED,
                OutboxEventTypes.USER_CART_ITEM_REMOVED,
                OutboxEventTypes.USER_CART_ITEM_UPDATED,
                OutboxEventTypes.USER_REVIEW_CREATED,
                OutboxEventTypes.USER_AFTER_SALE_APPLIED,
                OutboxEventTypes.USER_AFTER_SALE_CANCELED,
                OutboxEventTypes.USER_AFTER_SALE_RETURN_SUBMITTED,
                OutboxEventTypes.USER_COUPON_CLAIMED,
                OutboxEventTypes.USER_ADDRESS_CREATED,
                OutboxEventTypes.USER_ADDRESS_UPDATED,
                OutboxEventTypes.USER_ADDRESS_DELETED,
                OutboxEventTypes.USER_ADDRESS_SET_DEFAULT
        );
    }

    @Override
    @Transactional
    public void consume(OutboxEvent event) throws Exception {
        if (!consumeLog.markOnce(event.getEventId(), name())) {
            log.debug("profile behavior event already consumed eventId={}", event.getEventId());
            return;
        }
        userProfileService.applyBehaviorEvent(event);
        log.info("profile behavior applied eventId={} type={}", event.getEventId(), event.getEventType());
    }
}
