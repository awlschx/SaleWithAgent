package com.chx.saleswithagent.Repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * Agent 写操作幂等/审计记录仓储（表 agent_write_requests，见 docs/sql/agent_write_request.sql）。
 * 业务动作与记录写入处于同一事务：动作失败时记录一并回滚，重试可以重新执行；
 * 成功时记录缓存响应，同用户同幂等键重放直接返回同一结果。
 */
@Repository
public class AgentWriteRepository {

    public record AgentWriteRecord(String action, String requestHash, String status, String responseJson) {
    }

    private final JdbcTemplate jdbc;

    public AgentWriteRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 恢复链路检查真实写结果（不锁定业务行，只读缓存状态）。 */
    public AgentWriteRecord findRecord(long userId, String idempotencyKey) {
        List<AgentWriteRecord> rows = jdbc.query(
                "SELECT action, request_hash, status, CAST(response_json AS CHAR) AS response_json " +
                        "FROM agent_write_requests WHERE user_id = ? AND idempotency_key = ?",
                (rs, i) -> new AgentWriteRecord(
                        rs.getString("action"),
                        rs.getString("request_hash"),
                        rs.getString("status"),
                        rs.getString("response_json")),
                userId, idempotencyKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void insertInProgress(long userId, String idempotencyKey, String action, String requestHash) {
        jdbc.update(
                "INSERT INTO agent_write_requests (user_id, idempotency_key, action, request_hash, status) " +
                        "VALUES (?, ?, ?, ?, 'IN_PROGRESS')",
                userId, idempotencyKey, action, requestHash);
    }

    /**
     * 锁定读取幂等记录。使用 FOR UPDATE 保证并发同键请求在看到已提交结果之前不会被放行。
     */
    public AgentWriteRecord findForUpdate(long userId, String idempotencyKey) {
        List<AgentWriteRecord> rows = jdbc.query(
                "SELECT action, request_hash, status, CAST(response_json AS CHAR) AS response_json " +
                        "FROM agent_write_requests WHERE user_id = ? AND idempotency_key = ? FOR UPDATE",
                (rs, i) -> new AgentWriteRecord(
                        rs.getString("action"),
                        rs.getString("request_hash"),
                        rs.getString("status"),
                        rs.getString("response_json")),
                userId, idempotencyKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void markSucceeded(long userId, String idempotencyKey, String responseJson) {
        jdbc.update(
                "UPDATE agent_write_requests SET status = 'SUCCEEDED', response_json = CAST(? AS JSON), " +
                        "updated_at = NOW() WHERE user_id = ? AND idempotency_key = ?",
                responseJson, userId, idempotencyKey);
    }
}
