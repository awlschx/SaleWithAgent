package com.chx.saleswithagent;

import com.chx.saleswithagent.Agent.AgentController.InternalController;
import com.chx.saleswithagent.Agent.PythonAgentReply;
import com.chx.saleswithagent.Agent.PythonAgentStream;
import com.chx.saleswithagent.Agent.Reply;
import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Controller.SeckillPaymentController;
import com.chx.saleswithagent.DTO.SeckillPaymentCallbackDTO;
import com.chx.saleswithagent.Interceptor.PythonAgentInterceptor;
import com.chx.saleswithagent.Repository.SupportRepository;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Result.SliceResult;
import com.chx.saleswithagent.Security.InternalTokenService;
import com.chx.saleswithagent.Security.JwtTokenService;
import com.chx.saleswithagent.Service.SeckillPaymentService;
import com.chx.saleswithagent.VO.MessageVO;
import com.sun.net.httpserver.HttpServer;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.HandlerMapping;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P0 安全与配置修复单元测试（纯离线，不依赖 MySQL / Redis / Python 进程）：
 * 1. InternalTokenService 空值 fail-closed 与常量时间比对；
 * 2. PythonAgentInterceptor 鉴权、X-User-Id 安全解析、会话归属 403/404；
 * 3. InternalController /conversations/{id}/context 纵深归属校验；
 * 4. SeckillPaymentController 空密钥 fail-closed；
 * 5. JwtTokenService 秒级 TTL 计算（7200s = 2h）与 jjwt 0.12.6 兼容；
 * 6. PythonAgentReply / PythonAgentStream 出站携带 X-Internal-Token。
 */
class SecurityP0Test {

    private static final String TEST_JWT_SECRET =
            "dGVzdC1qd3Qtc2VjcmV0LWtleS1vbmx5LWZvci11bml0LXRlc3RzLTEyMzQ=";

    private HttpServer server;

    @AfterEach
    void tearDown() {
        UserContext.clear();
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @Test
    void internalTokenServiceFailsClosedOnBlankConfigOrMissingHeader() {
        InternalTokenService emptyCfg = new InternalTokenService("");
        assertFalse(emptyCfg.identify(""));
        assertFalse(emptyCfg.identify("any"));
        assertFalse(emptyCfg.identify(1L, null));

        InternalTokenService blankCfg = new InternalTokenService("   ");
        assertFalse(blankCfg.identify("   "));

        InternalTokenService nullCfg = new InternalTokenService(null);
        assertFalse(nullCfg.identify(null));
        assertFalse(nullCfg.identify("secret"));

        InternalTokenService configured = new InternalTokenService("s3cr3t-token");
        assertFalse(configured.identify(null));
        assertFalse(configured.identify(""));
        assertFalse(configured.identify("   "));
        assertFalse(configured.identify("s3cr3t-toke"));
        assertFalse(configured.identify("S3CR3T-TOKEN"));
        assertTrue(configured.identify("s3cr3t-token"));
        assertTrue(configured.identify(42L, "s3cr3t-token"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void pythonAgentInterceptorEnforcesTokenUserIdAndConversationOwnership() throws Exception {
        InternalTokenService tokenService = new InternalTokenService("secret-xyz");
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ObjectMapper mapper = new ObjectMapper();
        PythonAgentInterceptor interceptor = new PythonAgentInterceptor(tokenService, jdbc, mapper);

        // 1. 缺失/错误 X-Internal-Token → 401，不查库不污染 UserContext
        MockHttpServletRequest badTokenReq = new MockHttpServletRequest("GET", "/internal/orders");
        badTokenReq.addHeader("X-User-Id", "8");
        MockHttpServletResponse badTokenResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(badTokenReq, badTokenResp, new Object()));
        assertEquals(401, badTokenResp.getStatus());
        assertNull(UserContext.getUserId());
        verifyNoInteractions(jdbc);

        // 2. 缺失/非数字/负数 X-User-Id → 400（不抛 NumberFormatException 导致 500）
        for (String badUid : new String[]{null, "", "abc", "-1"}) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/internal/orders");
            req.addHeader("X-Internal-Token", "secret-xyz");
            if (badUid != null) {
                req.addHeader("X-User-Id", badUid);
            }
            MockHttpServletResponse resp = new MockHttpServletResponse();
            assertFalse(interceptor.preHandle(req, resp, new Object()));
            assertEquals(400, resp.getStatus());
            assertNull(UserContext.getUserId());
        }

        // 3. 系统商品同步端点 /internal/products/all 允许 X-User-Id=0
        MockHttpServletRequest catalogReq = new MockHttpServletRequest("GET", "/internal/products/all");
        catalogReq.addHeader("X-Internal-Token", "secret-xyz");
        catalogReq.addHeader("X-User-Id", "0");
        MockHttpServletResponse catalogResp = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(catalogReq, catalogResp, new Object()));
        assertEquals(0L, UserContext.getUserId());
        UserContext.clear();

        // 4. 会话不存在 → 404
        when(jdbc.query(anyString(), any(RowMapper.class), eq(999L))).thenReturn(List.of());
        MockHttpServletRequest missingConvReq = new MockHttpServletRequest("GET", "/internal/conversations/999/context");
        missingConvReq.addHeader("X-Internal-Token", "secret-xyz");
        missingConvReq.addHeader("X-User-Id", "8");
        missingConvReq.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("id", "999"));
        MockHttpServletResponse missingConvResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(missingConvReq, missingConvResp, new Object()));
        assertEquals(404, missingConvResp.getStatus());
        assertNull(UserContext.getUserId());

        // 5. 跨用户越权访问他人会话 → 403
        when(jdbc.query(anyString(), any(RowMapper.class), eq(10L))).thenReturn(List.of(8L));
        MockHttpServletRequest hijackReq = new MockHttpServletRequest("GET", "/internal/conversations/10/context");
        hijackReq.addHeader("X-Internal-Token", "secret-xyz");
        hijackReq.addHeader("X-User-Id", "9");
        hijackReq.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("id", "10"));
        MockHttpServletResponse hijackResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(hijackReq, hijackResp, new Object()));
        assertEquals(403, hijackResp.getStatus());
        assertNull(UserContext.getUserId());

        // 6. 会话归属本人 → 放行并写入 UserContext
        MockHttpServletRequest ownerReq = new MockHttpServletRequest("GET", "/internal/conversations/10/context");
        ownerReq.addHeader("X-Internal-Token", "secret-xyz");
        ownerReq.addHeader("X-User-Id", "8");
        ownerReq.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("id", "10"));
        MockHttpServletResponse ownerResp = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(ownerReq, ownerResp, new Object()));
        assertEquals(8L, UserContext.getUserId());
    }

    @Test
    void internalControllerEnforcesConversationOwnershipInDepth() {
        InternalController controller = new InternalController();
        SupportRepository supportRepository = mock(SupportRepository.class);
        ReflectionTestUtils.setField(controller, "supportRepository", supportRepository);

        UserContext.setUserId(8L);
        when(supportRepository.findConversationOwner(404)).thenReturn(null);
        ResponseEntity<Result<?>> notFound = controller.agentGetContext(404, 100);
        assertEquals(404, notFound.getStatusCode().value());

        when(supportRepository.findConversationOwner(10)).thenReturn(99L);
        ResponseEntity<Result<?>> forbidden = controller.agentGetContext(10, 100);
        assertEquals(403, forbidden.getStatusCode().value());

        when(supportRepository.findConversationOwner(11)).thenReturn(8L);
        when(supportRepository.getMessages(11, 100, 50L))
                .thenReturn(SliceResult.of(List.of(), false, null));
        ResponseEntity<Result<?>> ok = controller.agentGetContext(11, 50);
        assertEquals(200, ok.getStatusCode().value());
    }

    @Test
    void paymentCallbackControllerFailsClosedWhenTokenUnconfigured() {
        SeckillPaymentService service = mock(SeckillPaymentService.class);
        SeckillPaymentController controller = new SeckillPaymentController(service, "");
        ResponseEntity<?> resp = controller.seckillCallback("", new SeckillPaymentCallbackDTO());
        assertEquals(401, resp.getStatusCode().value());
        verifyNoInteractions(service);
    }

    @Test
    void jwtTokenServiceUsesSecondsForTtlAndRoundTripsWithUnifiedJjwt() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        assertThrows(IllegalArgumentException.class, () -> new JwtTokenService("", 7200, redis));
        assertThrows(IllegalArgumentException.class, () -> new JwtTokenService(TEST_JWT_SECRET, 0, redis));

        JwtTokenService jwt = new JwtTokenService(TEST_JWT_SECRET, 7200L, redis);
        String userToken = jwt.generateToken(101L);
        Claims userClaims = jwt.parseClaims(userToken);
        assertEquals("101", userClaims.getSubject());
        assertTrue(jwt.isUserToken(userClaims));
        assertFalse(jwt.isAdminToken(userClaims));
        assertEquals(7_200_000L, userClaims.getExpiration().getTime() - userClaims.getIssuedAt().getTime());

        String adminToken = jwt.generateAdminToken(7L, "SUPER_ADMIN");
        Claims adminClaims = jwt.parseClaims(adminToken);
        assertEquals("7", adminClaims.getSubject());
        assertTrue(jwt.isAdminToken(adminClaims));
        assertEquals(7_200_000L, adminClaims.getExpiration().getTime() - adminClaims.getIssuedAt().getTime());
    }

    @Test
    void pythonAgentReplyAndStreamSendInternalTokenHeader() throws Exception {
        AtomicReference<String> chatToken = new AtomicReference<>();
        AtomicReference<String> streamToken = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/agent/chat", exchange -> {
            chatToken.set(exchange.getRequestHeaders().getFirst("X-Internal-Token"));
            byte[] resp = "{\"content\":\"ok\",\"status\":\"SENT\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.createContext("/agent/chat/stream", exchange -> {
            streamToken.set(exchange.getRequestHeaders().getFirst("X-Internal-Token"));
            byte[] resp = "event: done\ndata: {\"content\":\"ok\",\"status\":\"SENT\"}\n\n"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        UserContext.setUserId(8L);
        PythonAgentReply replyClient = new PythonAgentReply(baseUrl, "shared-internal-secret");
        Reply reply = replyClient.reply(1L, 2L, "hello");
        assertNotNull(reply);
        assertEquals("shared-internal-secret", chatToken.get());

        SupportRepository repo = mock(SupportRepository.class);
        MessageVO saved = new MessageVO();
        saved.setId(99);
        saved.setContent("ok");
        when(repo.insertReply(1, "ok", "assistant")).thenReturn(saved);
        PythonAgentStream streamClient = new PythonAgentStream(baseUrl, "shared-internal-secret", new ObjectMapper(), repo);
        MessageVO userMsg = new MessageVO();
        userMsg.setId(2);
        userMsg.setContent("hello");
        streamClient.stream(1, userMsg, 2L, "hello", 8L).writeTo(new ByteArrayOutputStream());
        assertEquals("shared-internal-secret", streamToken.get());
    }
}
