package com.chx.saleswithagent.Agent.AgentService;

import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Java → Python 的语义记忆清理客户端：用户清除画像时，除清 MySQL 元数据外，
 * 尽力通知 Python 删除 Milvus 中 user_id 对应的向量（失败只告警，检索时用 Java resolve 回表过滤过期向量）。
 */
@Component
@Slf4j
public class SemanticMemoryClient {

    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofMillis(300))
            .build();

    @Value("${app.agent.base_url:http://127.0.0.1:8000}")
    private String pythonBaseUrl;

    @Value("${app.internal.token:}")
    private String internalToken;

    @Resource
    private ObjectMapper objectMapper;

    public record VectorSyncResult(boolean ok, String error) {
    }

    /**
     * Java 权威元数据 → Python：把一条 PENDING/FAILED 语义记忆补齐到 Milvus。
     * 由 UserMemoryVectorSyncService 定时重试调用；HTTP 超时/非 200 均视为可重试失败。
     */
    public VectorSyncResult syncMemoryVector(long memoryId, long userId, String memoryType,
                                             String content, String sourceId) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("memoryId", memoryId);
            body.put("userId", userId);
            body.put("memoryType", memoryType);
            body.put("content", content);
            body.put("sourceId", sourceId);
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(pythonBaseUrl + "/internal/profile/memory/vector-sync"))
                    .timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Token", internalToken == null ? "" : internalToken)
                    .header("X-User-Id", String.valueOf(userId))
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                return new VectorSyncResult(true, null);
            }
            if (response.statusCode() == 422) {
                return new VectorSyncResult(false, validationError(response.body()));
            }
            return new VectorSyncResult(false,
                    "python vector-sync status=" + response.statusCode());
        } catch (Exception e) {
            return new VectorSyncResult(false, "python vector-sync error=" + e.getClass().getSimpleName());
        }
    }

    // FastAPI 的 detail 可能包含原始记忆正文。只取校验位置，不记录响应或输入值。
    private String validationError(String body) {
        String prefix = "python vector-sync status=422";
        try {
            var location = objectMapper.readTree(body).path("detail").path(0).path("loc");
            if ("body".equals(location.path(0).asText(""))) {
                String field = location.path(1).asText("");
                if (Set.of("memoryId", "userId", "memoryType", "content", "sourceId").contains(field)) {
                    return prefix + " field=" + field;
                }
                return prefix + " location=body";
            }
        } catch (RuntimeException ignored) {
            // 非标准响应仅保留状态码。
        }
        return prefix;
    }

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
