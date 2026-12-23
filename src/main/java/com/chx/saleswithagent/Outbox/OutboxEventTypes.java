package com.chx.saleswithagent.Outbox;

/**
 * 阶段 1 事件类型常量。
 *
 * 事件契约一旦发布就要向后兼容：只加字段、不删字段；需要破坏性变更时升 version。
 */
public final class OutboxEventTypes {

    private OutboxEventTypes() {
    }

    public static final String AGGREGATE_ORDER = "ORDER";

    public static final String ORDER_CREATED = "order.created";
    public static final String ORDER_CANCELED = "order.canceled";
    /** 秒杀订单支付成功（普通订单当前下单即待发货，不使用该事件） */
    public static final String ORDER_PAID = "order.paid";
    /** 秒杀订单已支付后售后退款完成 */
    public static final String ORDER_REFUNDED = "order.refunded";

    /** 用户画像行为事件（Java 业务事务内写 Outbox，Kafka 画像消费者异步聚合） */
    public static final String AGGREGATE_USER = "USER";
    public static final String USER_FAVORITE_ADDED = "user.favorite.added";
    public static final String USER_FAVORITE_REMOVED = "user.favorite.removed";
    public static final String USER_CART_ITEM_ADDED = "user.cart.item_added";
    public static final String USER_CART_ITEM_REMOVED = "user.cart.item_removed";
    public static final String USER_CART_ITEM_UPDATED = "user.cart.item_updated";
    public static final String USER_REVIEW_CREATED = "user.review.created";
    public static final String USER_AFTER_SALE_APPLIED = "user.after_sale.applied";
    public static final String USER_AFTER_SALE_CANCELED = "user.after_sale.canceled";
    public static final String USER_AFTER_SALE_RETURN_SUBMITTED = "user.after_sale.return_submitted";
    public static final String USER_COUPON_CLAIMED = "user.coupon.claimed";
    public static final String USER_ADDRESS_CREATED = "user.address.created";
    public static final String USER_ADDRESS_UPDATED = "user.address.updated";
    public static final String USER_ADDRESS_DELETED = "user.address.deleted";
    public static final String USER_ADDRESS_SET_DEFAULT = "user.address.set_default";
}
