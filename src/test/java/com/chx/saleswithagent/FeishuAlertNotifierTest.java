package com.chx.saleswithagent;

import com.chx.saleswithagent.Service.FeishuAlertNotifier;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 飞书群机器人 webhook 载荷与签名发送测试（使用本地 HTTP Server，不访问外网）。 */
class FeishuAlertNotifierTest {

    @Test
    void sendsSignedTextPayloadToConfiguredWebhook() throws Exception {
        AtomicReference<String> received = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"code\":0,\"msg\":\"success\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
            ObjectMapper mapper = new ObjectMapper();
            FeishuAlertNotifier notifier = new FeishuAlertNotifier(true, url, "test-secret", 2000, mapper);

            assertTrue(notifier.send("【秒杀告警】测试消息"));
            assertNotNull(received.get());
            JsonNode payload = mapper.readTree(received.get());
            assertEquals("text", payload.path("msg_type").asText());
            assertEquals("【秒杀告警】测试消息", payload.path("content").path("text").asText());
            String timestamp = payload.path("timestamp").asText();
            assertFalse(timestamp.isBlank());
            assertEquals(expectedSign(timestamp, "test-secret"), payload.path("sign").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void skipsWhenWebhookNotConfigured() {
        FeishuAlertNotifier notifier = new FeishuAlertNotifier(true, "", "", 1000, new ObjectMapper());
        assertFalse(notifier.isConfigured());
        assertFalse(notifier.send("skip"));
        FeishuAlertNotifier disabled = new FeishuAlertNotifier(false, "http://127.0.0.1:1/hook", "", 1000, new ObjectMapper());
        assertFalse(disabled.isConfigured());
        assertFalse(disabled.send("skip"));
    }

    private String expectedSign(String timestamp, String secret) throws Exception {
        String stringToSign = timestamp + "\n" + secret;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(stringToSign.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getEncoder().encodeToString(mac.doFinal(new byte[0]));
    }
}
