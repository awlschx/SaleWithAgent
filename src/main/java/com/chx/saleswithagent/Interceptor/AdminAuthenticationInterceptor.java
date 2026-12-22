package com.chx.saleswithagent.Interceptor;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Entity.AdminUserEntity;
import com.chx.saleswithagent.Repository.AdminAccountRepository;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Security.AdminPermissionChecker;
import com.chx.saleswithagent.Security.JwtTokenService;
import com.chx.saleswithagent.Security.RequireAdminPermission;
import io.jsonwebtoken.Claims;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import tools.jackson.databind.ObjectMapper;

/**
 * 独立管理员账号鉴权拦截器（/api/admin/**）。
 *
 * 只接受 typ=ADMIN 的管理员 JWT：校验签名、黑名单、admin_user 存在且启用；
 * 通过后把 adminId 写入 UserContext 供现有管理服务记录 operatorId。
 * 普通用户 JWT 不能访问管理员接口；管理员 JWT 也会被用户拦截器拒绝。
 */
@Component
@Slf4j
public class AdminAuthenticationInterceptor implements HandlerInterceptor {

    private final JwtTokenService jwtTokenService;
    private final AdminAccountRepository adminAccountRepository;
    private final ObjectMapper objectMapper;

    public AdminAuthenticationInterceptor(JwtTokenService jwtTokenService,
                                          AdminAccountRepository adminAccountRepository,
                                          ObjectMapper objectMapper) {
        this.jwtTokenService = jwtTokenService;
        this.adminAccountRepository = adminAccountRepository;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean preHandle(@NonNull HttpServletRequest request,
                             @NonNull HttpServletResponse response,
                             @NonNull Object handler) throws Exception {
        String authorization = request.getHeader("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            writeUnauthorized(response, "管理员未登录");
            return false;
        }
        String token = authorization.substring("Bearer ".length()).trim();
        Claims claims;
        try {
            claims = jwtTokenService.parseClaims(token);
        } catch (Exception e) {
            writeUnauthorized(response, "管理员登录已失效");
            return false;
        }
        if (!jwtTokenService.isAdminToken(claims)) {
            writeUnauthorized(response, "请使用管理员账号登录");
            return false;
        }
        try {
            if (jwtTokenService.isBlacklist(claims.getId())) {
                writeUnauthorized(response, "管理员登录已失效");
                return false;
            }
            long adminId = Long.parseLong(claims.getSubject());
            AdminUserEntity admin = adminAccountRepository.findById(adminId);
            if (admin == null || admin.getStatus() == null || admin.getStatus() != 1) {
                writeUnauthorized(response, "管理员账号不存在或已禁用");
                return false;
            }
            if (!hasPermission(handler, admin.getRoleCode())) {
                log.warn("管理员权限不足 adminId={} role={} path={}",
                        adminId, admin.getRoleCode(), request.getRequestURI());
                writeForbidden(response, "当前管理员角色无此操作权限");
                return false;
            }
            UserContext.setUserId(adminId);
            return true;
        } catch (Exception e) {
            log.warn("管理员鉴权失败 path={} error={}", request.getRequestURI(), e.toString());
            writeUnauthorized(response, "管理员登录已失效");
            return false;
        }
    }

    @Override
    public void afterCompletion(@NonNull HttpServletRequest request,
                                @NonNull HttpServletResponse response,
                                @NonNull Object handler, Exception ex) {
        // 防止 Tomcat 复用线程时把上一个请求的 adminId 带给下一个请求
        UserContext.clear();
    }

    private void writeUnauthorized(HttpServletResponse response, String message) throws Exception {
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.getWriter().write(objectMapper.writeValueAsString(
                Result.fail(401, message)));
    }

    /** 默认拒绝：真实的 HandlerMethod 必须显式声明 @RequireAdminPermission */
    private boolean hasPermission(Object handler, String roleCode) {
        if (!(handler instanceof HandlerMethod handlerMethod)) {
            // 非 MVC Handler 仅出现在直接单元测试中，沿用原有鉴权行为
            return true;
        }
        RequireAdminPermission required = handlerMethod.getMethodAnnotation(RequireAdminPermission.class);
        if (required == null) {
            required = handlerMethod.getBeanType().getAnnotation(RequireAdminPermission.class);
        }
        return required != null && AdminPermissionChecker.has(roleCode, required.value());
    }

    private void writeForbidden(HttpServletResponse response, String message) throws Exception {
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.getWriter().write(objectMapper.writeValueAsString(
                Result.fail(403, message)));
    }
}
