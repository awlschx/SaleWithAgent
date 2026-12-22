package com.chx.saleswithagent.Agent;

import com.chx.saleswithagent.Common.TraceContext;
import com.chx.saleswithagent.Repository.SupportRepository;
import com.chx.saleswithagent.VO.MessageVO;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.core.SpringProperties;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PythonAgentStream 单元测试：用 JDK 内置 HttpServer 模拟 Python SSE，不连 DB、不连真实 Python。
 */
class PythonAgentStreamTest {

    private HttpServer server;
    private volatile String lastUpgradeHeader;
    private volatile String lastRequestIdHeader;
    private final ObjectMapper mapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String startUpstream(int status, String body) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/agent/chat/stream", exchange -> {
            lastUpgradeHeader = exchange.getRequestHeaders().getFirst("Upgrade");
            lastRequestIdHeader = exchange.getRequestHeaders().getFirst(TraceContext.HEADER);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(status, status == 200 ? 0 : bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
                os.flush();
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static MessageVO userMessage() {
        MessageVO vo = new MessageVO();
        vo.setId(10);
        vo.setRole("user");
        vo.setContent("hi");
        return vo;
    }

    private static int count(String text, String part) {
        int n = 0;
        int i = 0;
        while ((i = text.indexOf(part, i)) >= 0) {
            n++;
            i += part.length();
        }
        return n;
    }

    static final class RecordingRepository extends SupportRepository {
        final List<String> replies = new ArrayList<>();
        final List<String> extras = new ArrayList<>();

        RecordingRepository() {
            super(null, null);
        }

        @Override
        public MessageVO insertReply(int conversationId, String content, String role) {
            return insertReply(conversationId, content, role, null);
        }

        @Override
        public MessageVO insertReply(int conversationId, String content, String role, String extraJson) {
            replies.add(content);
            extras.add(extraJson);
            MessageVO vo = new MessageVO();
            vo.setId(100 + replies.size());
            vo.setRole(role);
            vo.setContent(content);
            return vo;
        }
    }

    @Test
    void flushEnabledForStreaming() {
        // 回归：Spring MVC 的 StreamingResponseBody 走 ServletServerHttpResponse，
        // 默认 getBody() 返回 nonFlushing 包装（flush 是空操作），SSE 会攒到响应结束才发。
        assertTrue(SpringProperties.getFlag("spring.http.response.flush.enabled"),
                "spring.properties 必须打开 spring.http.response.flush.enabled=true");
    }

    @Test
    void relaysFramesAndPersistsReplyBeforeDone() throws Exception {
        String sse = """
                event: start
                data: {"conversation_id":1}

                : ping

                event: token
                data: {"text":"你好"}

                event: done
                data: {"content":"你好","status":"SENT"}

                """;
        String base = startUpstream(200, sse);
        RecordingRepository repo = new RecordingRepository();
        PythonAgentStream stream = new PythonAgentStream(base, mapper, repo);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        MDC.put(TraceContext.MDC_KEY, "trace-test-123");
        try {
            stream.stream(1, userMessage(), 10L, "hi", 7L).writeTo(out);
        } finally {
            MDC.remove(TraceContext.MDC_KEY);
        }
        String text = out.toString(StandardCharsets.UTF_8);

        assertTrue("trace-test-123".equals(lastRequestIdHeader),
                "Java→Python 必须透传 X-Request-Id=" + lastRequestIdHeader);
        assertTrue(text.contains("event: meta"), text);
        assertTrue(text.contains("\"userMessage\""), text);
        assertTrue(text.contains(": ping"), text);
        assertTrue(text.contains("event: token"), text);
        // 回归：JDK HttpClient 默认 HTTP/2 会发 h2c 升级头，uvicorn 收到后读不到 body → FastAPI 422
        assertNull(lastUpgradeHeader, "必须走 HTTP/1.1，不能发 Upgrade: h2c");
        assertTrue(text.contains("event: persisted"), text);
        assertTrue(text.contains("\"reply\""), text);
        assertTrue(text.indexOf("event: persisted") < text.indexOf("event: done"), text);
        assertTrue(text.endsWith("event: done\ndata: {\"content\":\"你好\",\"status\":\"SENT\"}\n\n"), text);
        assertEquals(List.of("你好"), repo.replies);
    }

    @Test
    void persistsUiActionExtraFromDoneFrame() throws Exception {
        String sse = """
                event: start
                data: {"conversation_id":1}

                event: done
                data: {"content":"请点击下方操作卡片打开订单详情，核对后由您在页面确认。","status":"SENT","ui_action":{"action":"order_cancel","params":{"orderNo":"SG1"},"requires_user_confirm":true}}

                """;
        String base = startUpstream(200, sse);
        RecordingRepository repo = new RecordingRepository();
        PythonAgentStream stream = new PythonAgentStream(base, mapper, repo);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.stream(1, userMessage(), 10L, "帮我取消订单", 7L).writeTo(out);
        String text = out.toString(StandardCharsets.UTF_8);

        assertTrue(text.contains("\"ui_action\""), text);
        assertTrue(text.contains("\"action\":\"order_cancel\""), text);
        assertEquals(1, repo.replies.size());
        assertTrue(repo.extras.getFirst().contains("\"ui_action\""), repo.extras.getFirst());
        assertTrue(repo.extras.getFirst().contains("\"order_cancel\""), repo.extras.getFirst());
    }

    @Test
    void persistsFallbackWhenUpstreamNon200() throws Exception {
        String base = startUpstream(500, "boom");
        RecordingRepository repo = new RecordingRepository();
        PythonAgentStream stream = new PythonAgentStream(base, mapper, repo);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.stream(1, userMessage(), 10L, "hi", 7L).writeTo(out);
        String text = out.toString(StandardCharsets.UTF_8);

        assertTrue(text.contains("event: meta"), text);
        assertEquals(1, count(text, "event: error"), text);
        assertTrue(text.contains("event: persisted"), text);
        assertEquals(List.of("助手暂时不可用，请稍后再试。"), repo.replies);
    }

    @Test
    void persistsFallbackWhenUpstreamSendsErrorFrame() throws Exception {
        String sse = """
                event: start
                data: {"conversation_id":1}

                event: error
                data: {"message":"回答中断，请重试"}

                """;
        String base = startUpstream(200, sse);
        RecordingRepository repo = new RecordingRepository();
        PythonAgentStream stream = new PythonAgentStream(base, mapper, repo);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.stream(1, userMessage(), 10L, "hi", 7L).writeTo(out);
        String text = out.toString(StandardCharsets.UTF_8);

        assertEquals(1, count(text, "event: error"), text);
        assertTrue(text.contains("event: persisted"), text);
        assertEquals(List.of("助手暂时不可用，请稍后再试。"), repo.replies);
    }
}
