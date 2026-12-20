package com.chx.saleswithagent.Interceptor;

import com.chx.saleswithagent.Result.Result;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 秒杀管理接口的第二因子鉴权：JWT 识别操作人（写入 UserContext），
 * X-Admin-Token 校验管理员共享密钥。两个拦截器同时命中 /api/admin/**。
 * 当前项目没有用户角色表，先用共享 token 作为最小权限控制；正式环境应替换为
 * 角色/权限模型或网关鉴权，并通过环境变量注入 SECKILL_ADMIN_TOKEN。
 */
@Component
@Slf4j
public class SeckillAdminInterceptor implements HandlerInterceptor {

    private final ObjectMapper objectMapper;
    private final String adminToken;

    public SeckillAdminInterceptor(ObjectMapper objectMapper,
                                   @Value("${app.seckill.admin-token}") String adminToken) {
        this.objectMapper = objectMapper;
        this.adminToken = adminToken;
    }

    @Override
    public boolean preHandle(@NonNull HttpServletRequest request,
                             @NonNull HttpServletResponse response,
                             @NonNull Object handler) throws Exception {
        String token = request.getHeader("X-Admin-Token");
        if (!tokenMatches(token)) {
            log.warn("秒杀管理接口鉴权失败 path={}", request.getRequestURI());
            writeUnauthorized(response);
            return false;
        }
        return true;
    }

    private boolean tokenMatches(String token) {
        if (token == null || adminToken == null) {
            return false;
        }
        return MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8),
                adminToken.getBytes(StandardCharsets.UTF_8));
    }

    private void writeUnauthorized(HttpServletResponse response) throws Exception {
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.getWriter().write(objectMapper.writeValueAsString(
                Result.fail(401, "管理员鉴权失败")));
    }
}
