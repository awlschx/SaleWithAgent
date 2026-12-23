package com.chx.saleswithagent.Agent.AgentService;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Java → Python 的语义记忆清理客户端：用户清除画像时，除清 MySQL 元数据外，
 * 尽力通知 Python 删除 Milvus 中 user_id 对应的向量（失败只告警，检索时用 Java resolve 回表过滤过期向量）。
 */
@Component
@Slf4j
public class SemanticMemoryClient {

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(300))
            .build();

    @Value("${app.agent.base_url:http://127.0.0.1:8000}")
    private String pythonBaseUrl;

    @Value("${app.internal.token:}")
    private String internalToken;

    public void clearUserMemories(long userId) {
        try {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(pythonBaseUrl + "/internal/profile/memory/clear"))
                    .timeout(Duration.ofSeconds(1))
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Token", internalToken == null ? "" : internalToken)
                    .header("X-User-Id", String.valueOf(userId))
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warn("semantic memory clear not acked userId={} status={}", userId, response.statusCode());
            }
        } catch (Exception e) {
            // 不阻断用户清除画像主数据；Milvus 过期向量由读取时 resolve 回表 + 下次清理兜底
            log.warn("semantic memory vector cleanup failed userId={} err={}", userId, e.toString());
        }
    }
}
