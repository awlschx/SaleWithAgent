package com.chx.saleswithagent.Outbox;

import java.util.Set;

/**
 * Outbox 消费者契约。
 *
 * 约定：
 * 1. 消费实现必须幂等（借助 consume_log，同一 event_id 只处理一次）；
 * 2. consume 抛异常 = 本次处理失败，relay 会把整个事件重试；
 * 3. 消费者不要依赖“只投递一次”，要按“至少一次”设计。
 */
public interface OutboxConsumer {

    /** 消费者唯一名，写入 consume_log，改名等于换消费者身份，注意历史幂等记录 */
    String name();

    /** 订阅的事件类型 */
    Set<String> eventTypes();

    /** 处理事件；失败抛异常 */
    void consume(OutboxEvent event) throws Exception;
}
