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
}
