package com.chx.saleswithagent.Interceptor;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Security.InternalTokenService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.NotNull;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.ModelAndView;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Slf4j
@Component
public class PythonAgentInterceptor implements HandlerInterceptor {

    private static final String CONVERSATIONS_PREFIX = "/internal/conversations/";

    private final InternalTokenService internalTokenService;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public PythonAgentInterceptor(InternalTokenService internalTokenService,
                                  JdbcTemplate jdbc,
                                  ObjectMapper objectMapper) {
        this.internalTokenService = internalTokenService;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean preHandle(@NotNull HttpServletRequest request,
                             @NotNull HttpServletResponse response,
                             @NotNull Object handler) throws Exception {
        // 1. 优先校验内部共享密钥，未鉴权请求不触碰业务解析或数据库
        boolean identify = internalTokenService.identify(request.getHeader("X-Internal-Token"));
        if (!identify) {
            writeErrorResponse(response, HttpServletResponse.SC_UNAUTHORIZED, "内部鉴权失败");
            return false;
        }

        // 2. 安全解析 X-User-Id（系统全量拉取商品允许 0；缺失或非法数字返回 400 而非 500）
        String rawUserId = request.getHeader("X-User-Id");
        if (rawUserId == null || rawUserId.isBlank()) {
            writeErrorResponse(response, HttpServletResponse.SC_BAD_REQUEST, "缺少或非法的 X-User-Id 请求头");
            return false;
        }
        final long userId;
        try {
            userId = Long.parseLong(rawUserId.trim());
        } catch (NumberFormatException e) {
            writeErrorResponse(response, HttpServletResponse.SC_BAD_REQUEST, "非法的 X-User-Id 请求头");
            return false;
        }
        if (userId < 0) {
            writeErrorResponse(response, HttpServletResponse.SC_BAD_REQUEST, "非法的 X-User-Id 请求头");
            return false;
        }

        // 3. 会话类内部接口恢复并强制校验会话归属（防止跨用户越权读取会话上下文）
        String rawConversationId = extractConversationId(request);
        if (rawConversationId != null) {
            final long conversationId;
            try {
                conversationId = Long.parseLong(rawConversationId.trim());
            } catch (NumberFormatException e) {
                writeErrorResponse(response, HttpServletResponse.SC_BAD_REQUEST, "非法的会话 ID");
                return false;
            }
            if (conversationId <= 0) {
                writeErrorResponse(response, HttpServletResponse.SC_BAD_REQUEST, "非法的会话 ID");
                return false;
            }
            List<Long> owners = jdbc.query(
                    "SELECT user_id FROM agent_conversations WHERE id = ?",
                    (rs, rowNum) -> rs.getLong("user_id"),
                    conversationId);
            if (owners.isEmpty()) {
                writeErrorResponse(response, HttpServletResponse.SC_NOT_FOUND, "会话不存在");
                return false;
            }
            Long trueUserId = owners.get(0);
            if (userId <= 0 || !Objects.equals(userId, trueUserId)) {
                writeErrorResponse(response, HttpServletResponse.SC_FORBIDDEN, "非当前用户会话");
                return false;
            }
        }

        // 鉴权与归属校验全部通过后再写入请求用户上下文，避免校验失败时 ThreadLocal 残留串用户
        UserContext.setUserId(userId);
        return true;
    }

    @SuppressWarnings("unchecked")
    private String extractConversationId(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null || !uri.startsWith(CONVERSATIONS_PREFIX)) {
            return null;
        }
        Object attr = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (attr instanceof Map<?, ?> vars) {
            Object id = vars.get("id");
            if (id != null) {
                return String.valueOf(id);
            }
        }
        String rest = uri.substring(CONVERSATIONS_PREFIX.length());
        int slash = rest.indexOf('/');
        String segment = slash >= 0 ? rest.substring(0, slash) : rest;
        return segment.isEmpty() ? null : segment;
    }

    private void writeErrorResponse(@NotNull HttpServletResponse response, int httpStatus, String message) {
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json;charset=UTF-8");
        response.setStatus(httpStatus);
        Result<?> fail = Result.fail(httpStatus, message);
        try {
            response.getWriter().write(objectMapper.writeValueAsString(fail));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void postHandle(HttpServletRequest request, HttpServletResponse response, Object handler, @Nullable ModelAndView modelAndView) throws Exception {
        HandlerInterceptor.super.postHandle(request, response, handler, modelAndView);
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, @Nullable Exception ex) throws Exception {
        UserContext.clear();
    }
}
