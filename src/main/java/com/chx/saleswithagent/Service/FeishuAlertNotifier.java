package com.chx.saleswithagent.Service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 飞书群机器人告警通知。
 *
 * 配置 FEISHU_WEBHOOK_URL 后启用；可选 FEISHU_WEBHOOK_SECRET 签名。
 * 发送异步执行，不阻塞告警巡检线程；网络失败只记日志，不影响业务/告警判定。
 * Feishu 自定义机器人签名：HMAC-SHA256，key 为 timestamp + "\n" + secret，空消息体。
 */
@Service
@Slf4j
public class FeishuAlertNotifier {

    private final boolean enabled;
    private final String webhookUrl;
    private final String secret;
    private final long timeoutMs;
    private final ObjectMapper objectMapper;

    public FeishuAlertNotifier(@Value("${app.alert.feishu.enabled:true}") boolean enabled,
                               @Value("${app.alert.feishu.webhook-url:}") String webhookUrl,
                               @Value("${app.alert.feishu.secret:}") String secret,
                               @Value("${app.alert.feishu.timeout-ms:3000}") long timeoutMs,
                               ObjectMapper objectMapper) {
        this.enabled = enabled;
        this.webhookUrl = webhookUrl == null ? "" : webhookUrl.trim();
        this.secret = secret == null ? "" : secret.trim();
        this.timeoutMs = Math.max(500, timeoutMs);
        this.objectMapper = objectMapper;
    }

    public boolean isConfigured() {
        return enabled && !webhookUrl.isEmpty();
    }

    /** 异步告警，供定时巡检调用；不阻塞主流程 */
    public void notifyAsync(String text) {
        if (!isConfigured() || text == null || text.isBlank()) {
            return;
        }
        CompletableFuture.runAsync(() -> send(text));
    }

    /** 同步发送，返回是否得到飞书成功响应；供测试和手动探测使用 */
    public boolean send(String text) {
        if (!isConfigured() || text == null || text.isBlank()) {
            return false;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("msg_type", "text");
            payload.put("content", Map.of("text", text));
            if (!secret.isEmpty()) {
                String timestamp = String.valueOf(System.currentTimeMillis() / 1000);
                payload.put("timestamp", timestamp);
                payload.put("sign", sign(timestamp, secret));
            }
            String body = objectMapper.writeValueAsString(payload);
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(timeoutMs))
                    .build();
            HttpRequest request = HttpRequest.newBuilder(URI.create(webhookUrl))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String responseBody = response.body() == null ? "" : response.body();
            boolean success = response.statusCode() >= 200 && response.statusCode() < 300
                    && isFeishuSuccess(responseBody);
            if (success) {
                log.info("飞书告警发送成功 status={}", response.statusCode());
            } else {
                log.warn("飞书告警发送失败 status={} body={}", response.statusCode(), responseBody);
            }
            return success;
        } catch (Exception e) {
            log.warn("飞书告警发送异常: {}", e.toString());
            return false;
        }
    }

    /** 飞书自定义机器人成功响应 code=0（新版本）或 StatusCode=0（旧版本） */
    private boolean isFeishuSuccess(String body) {
        try {
            var node = objectMapper.readTree(body);
            if (node.has("code")) {
                return node.path("code").asInt(-1) == 0;
            }
            if (node.has("StatusCode")) {
                return node.path("StatusCode").asInt(-1) == 0;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private String sign(String timestamp, String secret) throws Exception {
        String stringToSign = timestamp + "\n" + secret;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(stringToSign.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] signData = mac.doFinal(new byte[0]);
        return Base64.getEncoder().encodeToString(signData);
    }
}
