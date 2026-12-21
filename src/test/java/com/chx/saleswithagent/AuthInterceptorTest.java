package com.chx.saleswithagent;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Entity.AdminUserEntity;
import com.chx.saleswithagent.Interceptor.AdminAuthenticationInterceptor;
import com.chx.saleswithagent.Interceptor.JwtAuthenticationInterceptor;
import com.chx.saleswithagent.Repository.AdminAccountRepository;
import com.chx.saleswithagent.Security.JwtTokenService;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 用户/管理员 token 边界单元测试：不依赖 Redis（黑名单查询已 mock），验证两个拦截器互不收错 token。
 */
class AuthInterceptorTest {

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @Test
    void adminInterceptorAcceptsAdminTokenAndSetsAdminContext() throws Exception {
        JwtTokenService jwt = mock(JwtTokenService.class);
        AdminAccountRepository repo = mock(AdminAccountRepository.class);
        Claims claims = mock(Claims.class);
        AdminUserEntity admin = new AdminUserEntity();
        admin.setId(7L);
        admin.setUsername("admin");
        admin.setStatus(1);
        when(jwt.parseClaims("admin-token")).thenReturn(claims);
        when(jwt.isAdminToken(claims)).thenReturn(true);
        when(claims.getId()).thenReturn("jti-1");
        when(claims.getSubject()).thenReturn("7");
        when(jwt.isBlacklist("jti-1")).thenReturn(false);
        when(repo.findById(7L)).thenReturn(admin);

        AdminAuthenticationInterceptor interceptor =
                new AdminAuthenticationInterceptor(jwt, repo, new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer admin-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(request, response, new Object()));
        assertEquals(7L, UserContext.getUserId());
    }

    @Test
    void adminInterceptorRejectsUserToken() throws Exception {
        JwtTokenService jwt = mock(JwtTokenService.class);
        AdminAccountRepository repo = mock(AdminAccountRepository.class);
        Claims claims = mock(Claims.class);
        when(jwt.parseClaims("user-token")).thenReturn(claims);
        when(jwt.isAdminToken(claims)).thenReturn(false);
        AdminAuthenticationInterceptor interceptor =
                new AdminAuthenticationInterceptor(jwt, repo, new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer user-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(401, response.getStatus());
        assertTrue(response.getContentAsString().contains("请使用管理员账号登录"));
    }

    @Test
    void adminInterceptorRejectsMissingHeaderAndDisabledAdmin() throws Exception {
        JwtTokenService jwt = mock(JwtTokenService.class);
        AdminAccountRepository repo = mock(AdminAccountRepository.class);
        AdminAuthenticationInterceptor interceptor =
                new AdminAuthenticationInterceptor(jwt, repo, new ObjectMapper());
        MockHttpServletRequest missing = new MockHttpServletRequest();
        MockHttpServletResponse result1 = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(missing, result1, new Object()));
        assertEquals(401, result1.getStatus());

        Claims claims = mock(Claims.class);
        AdminUserEntity disabled = new AdminUserEntity();
        disabled.setId(8L);
        disabled.setStatus(0);
        when(jwt.parseClaims("admin-token")).thenReturn(claims);
        when(jwt.isAdminToken(claims)).thenReturn(true);
        when(claims.getId()).thenReturn("jti-2");
        when(jwt.isBlacklist("jti-2")).thenReturn(false);
        when(claims.getSubject()).thenReturn("8");
        when(repo.findById(8L)).thenReturn(disabled);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer admin-token");
        MockHttpServletResponse result2 = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request, result2, new Object()));
        assertTrue(result2.getContentAsString().contains("不存在或已禁用"));
    }

    @Test
    void userInterceptorRejectsAdminToken() throws Exception {
        JwtTokenService jwt = mock(JwtTokenService.class);
        Claims claims = mock(Claims.class);
        when(jwt.parseClaims("admin-token")).thenReturn(claims);
        when(jwt.isAdminToken(claims)).thenReturn(true);
        JwtAuthenticationInterceptor interceptor =
                new JwtAuthenticationInterceptor(jwt, new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer admin-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(401, response.getStatus());
        assertTrue(response.getContentAsString().contains("请使用用户账号登录"));
    }
}
