package com.chx.saleswithagent.Outbox;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 消费幂等：每个 (event_id, consumer_name) 只允许成功处理一次。
 *
 * 注意：markOnce 必须和消费者业务写在同一事务里调用；
 * 如果业务写失败回滚，consume_log 也会回滚，relay 重试时可以重新处理。
 */
@Component
public class ConsumeLog {

    private final JdbcTemplate jdbc;

    public ConsumeLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 返回 true 表示本次是第一次处理；false 表示已经处理过，直接跳过 */
    public boolean markOnce(String eventId, String consumerName) {
        return jdbc.update(
                "INSERT IGNORE INTO consume_log (event_id, consumer_name) VALUES (?, ?)",
                eventId, consumerName) == 1;
    }
}
