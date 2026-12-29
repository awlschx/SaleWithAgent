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
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import static org.mockito.Mockito.*;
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
        final List<String> removedApprovalCards = new ArrayList<>();

        RecordingRepository() {
            super(null, null);
        }

        @Override
        public boolean removeApprovalCardMessage(int conversationId, long userId, String approvalId) {
            removedApprovalCards.add(conversationId + ":" + userId + ":" + approvalId);
            return true;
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
    @SuppressWarnings("unchecked")
    void disconnectedKeyedTurnPersistsReplyAndReplaysWithoutSecondUpstreamRequest() throws Exception {
        var repo = mock(SupportRepository.class);
        var client = mock(HttpClient.class);
        HttpResponse<InputStream> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        String done = "event: done\ndata: {\"status\":\"SENT\",\"content\":\"已查询\"}\n\n";
        when(response.body()).thenReturn(new ByteArrayInputStream(done.getBytes(StandardCharsets.UTF_8)));
        when(client.send(any(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any()))
                .thenReturn(response);
        var stream = new PythonAgentStream("http://localhost", mapper, repo, client);
        var user = userMessage();
        user.setExtra(mapper.createObjectNode().put("clientMessageId", "c1"));
        var saved = new MessageVO();
        saved.setId(99);
        saved.setContent("已查询");
        when(repo.completeTurn(1, user.getId(), "已查询", null)).thenReturn(saved);

        stream.stream(1, user, user.getId(), "hi", 42).writeTo(new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("client disconnected");
            }
        });
        var output = new ByteArrayOutputStream();
        stream.replay(user, null).writeTo(output);
        assertTrue(output.toString(StandardCharsets.UTF_8).contains("AWAITING_REPLY"));
        output.reset();
        stream.replay(user, saved).writeTo(output);
        String events = output.toString(StandardCharsets.UTF_8);
        assertTrue(events.contains("event: persisted"));
        assertTrue(events.contains("已查询"));
        verify(repo).completeTurn(1, user.getId(), "已查询", null);
        verify(client).send(any(), any());
        verifyNoMoreInteractions(client);
    }

    @Test
    void idleUpstreamReadTimeoutPersistsFallbackInsteadOfHanging() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/agent/chat/stream", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("event: start\ndata: {\"conversation_id\":1}\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
                Thread.sleep(1500); // 模拟上游不再发送心跳/token
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        var repo = mock(SupportRepository.class);
        var saved = new MessageVO();
        saved.setId(77);
        saved.setRole("assistant");
        saved.setContent("助手暂时不可用，请稍后再试。");
        when(repo.insertReply(1, "助手暂时不可用，请稍后再试。", "assistant")).thenReturn(saved);

        PythonAgentStream stream = new PythonAgentStream(base, mapper, repo,
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(), 0.2);
        long started = System.nanoTime();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.stream(1, userMessage(), 10L, "hi", 42L).writeTo(out);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        assertTrue(elapsedMs < 1300, "SSE 上游静默应被读取空闲超时中断，实际耗时 " + elapsedMs + "ms");
        verify(repo).insertReply(1, "助手暂时不可用，请稍后再试。", "assistant");
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("event: error"),
                "空闲超时应向前端发送 error 帧并落兜底回复");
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
    void persistsApprovalExtraFromDoneFrame() throws Exception {
        String sse = """
                event: start
                data: {"conversation_id":1}

                event: approval
                data: {"id":"appr-1","kind":"action_write","status":"pending","action":"order_cancel","action_id":"a1","title":"取消订单","summary":"订单号：SG1"}

                event: done
                data: {"content":"以下操作需要你确认后才会执行","status":"SENT","approval":{"id":"appr-1","kind":"action_write","status":"pending","action":"order_cancel","action_id":"a1","title":"取消订单","summary":"订单号：SG1"}}

                """;
        String base = startUpstream(200, sse);
        RecordingRepository repo = new RecordingRepository();
        PythonAgentStream stream = new PythonAgentStream(base, mapper, repo);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.stream(1, userMessage(), 10L, "取消订单 SG1", 7L).writeTo(out);
        String text = out.toString(StandardCharsets.UTF_8);

        assertTrue(text.contains("event: approval"), text);
        assertEquals(1, repo.replies.size());
        assertTrue(repo.extras.getFirst().contains("\"approval\""), repo.extras.getFirst());
        assertTrue(repo.extras.getFirst().contains("\"appr-1\""), repo.extras.getFirst());
        assertTrue(repo.removedApprovalCards.isEmpty());
    }

    @Test
    void removesApprovalCardAndDoesNotPersistResolutionAsNewApproval() throws Exception {
        String sse = """
                event: start
                data: {"conversation_id":1}

                event: approval_resolved
                data: {"id":"appr-1","status":"approved","decision":"确认执行","action":"order_cancel","action_id":"a1"}

                event: done
                data: {"content":"订单 SG1 已取消。","status":"SENT","approval_resolution":{"id":"appr-1","status":"approved","decision":"确认执行","action":"order_cancel","action_id":"a1"},"write_result":{"ok":true,"action":"order_cancel","summary":"订单 SG1 已取消。","uncertain":false}}

                """;
        String base = startUpstream(200, sse);
        RecordingRepository repo = new RecordingRepository();
        PythonAgentStream stream = new PythonAgentStream(base, mapper, repo);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.stream(1, userMessage(), 10L, "确认执行", 7L).writeTo(out);
        String text = out.toString(StandardCharsets.UTF_8);

        assertTrue(text.contains("event: approval_resolved"), text);
        assertEquals(List.of("1:7:appr-1"), repo.removedApprovalCards, "确认完成后应删除原审批卡片消息");
        assertEquals(1, repo.replies.size());
        assertEquals(null, repo.extras.getFirst(), "终态不应再作为新的待确认审批落库");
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

    @Test
    void failedStreamMarksTaskFailedInsteadOfSucceeded() throws Exception {
        String base = startUpstream(500, "boom");
        var repo = mock(SupportRepository.class);
        var saved = new MessageVO();
        saved.setId(88);
        saved.setRole("assistant");
        saved.setContent("助手暂时不可用，请稍后再试。");
        when(repo.completeTaskTurn(eq(1), eq(10), eq("助手暂时不可用，请稍后再试。"),
                isNull(), eq(99L), eq("tok-1"), eq("FAILED"), anyString())).thenReturn(saved);

        PythonAgentStream stream = new PythonAgentStream(base, mapper, repo);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.stream(1, userMessage(), 10L, "hi", 7L, 99L, "tok-1").writeTo(out);

        verify(repo).completeTaskTurn(eq(1), eq(10), eq("助手暂时不可用，请稍后再试。"),
                isNull(), eq(99L), eq("tok-1"), eq("FAILED"), contains("500"));
        verify(repo, never()).completeTurn(anyInt(), anyInt(), anyString(), any(), anyLong(), anyString());
    }

    @Test
    void writeStartedStreamDropMarksTaskNeedsReviewWithSafeMessage() throws Exception {
        String sse = """
                event: start
                data: {"conversation_id":1}

                event: tool
                data: {"name":"write:order_cancel","action_id":"act-1"}

                """;
        String base = startUpstream(200, sse);
        var repo = mock(SupportRepository.class);
        when(repo.markTaskWriteStarted(101L, "tok-w", "order_cancel", "act-1")).thenReturn(true);
        var saved = new MessageVO();
        saved.setId(89);
        saved.setRole("assistant");
        saved.setContent("needs review");
        when(repo.completeTaskTurn(eq(1), eq(10), contains("未自动重试"),
                isNull(), eq(101L), eq("tok-w"), eq("NEEDS_REVIEW"), anyString())).thenReturn(saved);

        PythonAgentStream stream = new PythonAgentStream(base, mapper, repo);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.stream(1, userMessage(), 10L, "取消订单", 7L, 101L, "tok-w").writeTo(out);

        verify(repo).markTaskWriteStarted(101L, "tok-w", "order_cancel", "act-1");
        verify(repo).completeTaskTurn(eq(1), eq(10), contains("未自动重试"),
                isNull(), eq(101L), eq("tok-w"), eq("NEEDS_REVIEW"), contains("write_stream_interrupted"));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("event: error"));
    }
}
