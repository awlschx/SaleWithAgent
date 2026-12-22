package com.chx.saleswithagent;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Controller.AdminAccountController;
import com.chx.saleswithagent.Controller.AdminProductController;
import com.chx.saleswithagent.DTO.AdminProductDTO;
import com.chx.saleswithagent.Entity.AdminUserEntity;
import com.chx.saleswithagent.Interceptor.AdminAuthenticationInterceptor;
import com.chx.saleswithagent.Repository.AdminAccountRepository;
import com.chx.saleswithagent.Security.AdminPermission;
import com.chx.saleswithagent.Security.AdminPermissionChecker;
import com.chx.saleswithagent.Security.JwtTokenService;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 四类管理员角色权限矩阵与拦截器默认拒绝行为测试（不依赖 Redis）。 */
class AdminRbacTest {

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @Test
    void rolePermissionMatrixMatchesAgreedRoles() {
        // SUPER_ADMIN 拥有全部权限
        assertTrue(AdminPermissionChecker.has("SUPER_ADMIN", AdminPermission.ADMIN_USER_MANAGE));
        assertTrue(AdminPermissionChecker.has("SUPER_ADMIN", AdminPermission.PRODUCT_MANAGE));
        assertTrue(AdminPermissionChecker.has("SUPER_ADMIN", AdminPermission.AFTER_SALE_REVIEW));

        // OPERATOR：可以管理运营/商品/订单/优惠券/轮播图，但不能审核售后、不能管理管理员账号
        assertTrue(AdminPermissionChecker.has("OPERATOR", AdminPermission.PRODUCT_MANAGE));
        assertTrue(AdminPermissionChecker.has("OPERATOR", AdminPermission.ORDER_MANAGE));
        assertTrue(AdminPermissionChecker.has("OPERATOR", AdminPermission.COUPON_MANAGE));
        assertTrue(AdminPermissionChecker.has("OPERATOR", AdminPermission.BANNER_MANAGE));
        assertTrue(AdminPermissionChecker.has("OPERATOR", AdminPermission.ACTIVITY_MANAGE));
        assertTrue(AdminPermissionChecker.has("OPERATOR", AdminPermission.ALERT_MANAGE));
        assertTrue(AdminPermissionChecker.has("OPERATOR", AdminPermission.AFTER_SALE_VIEW));
        assertFalse(AdminPermissionChecker.has("OPERATOR", AdminPermission.AFTER_SALE_REVIEW));
        assertFalse(AdminPermissionChecker.has("OPERATOR", AdminPermission.ADMIN_USER_MANAGE));

        // AFTER_SALE_REVIEWER：售后查看/审核 + 订单只读，不参与商品/活动/运营管理
        assertTrue(AdminPermissionChecker.has("AFTER_SALE_REVIEWER", AdminPermission.AFTER_SALE_REVIEW));
        assertTrue(AdminPermissionChecker.has("AFTER_SALE_REVIEWER", AdminPermission.ORDER_VIEW));
        assertFalse(AdminPermissionChecker.has("AFTER_SALE_REVIEWER", AdminPermission.ORDER_MANAGE));
        assertFalse(AdminPermissionChecker.has("AFTER_SALE_REVIEWER", AdminPermission.ALERT_MANAGE));
        assertFalse(AdminPermissionChecker.has("AFTER_SALE_REVIEWER", AdminPermission.PRODUCT_VIEW));
        assertFalse(AdminPermissionChecker.has("AFTER_SALE_REVIEWER", AdminPermission.ACTIVITY_VIEW));

        // MONITOR_VIEWER：所有业务菜单只读，不允许任何写操作
        assertTrue(AdminPermissionChecker.has("MONITOR_VIEWER", AdminPermission.DASHBOARD_VIEW));
        assertTrue(AdminPermissionChecker.has("MONITOR_VIEWER", AdminPermission.PRODUCT_VIEW));
        assertTrue(AdminPermissionChecker.has("MONITOR_VIEWER", AdminPermission.RECONCILE_VIEW));
        assertFalse(AdminPermissionChecker.has("MONITOR_VIEWER", AdminPermission.PRODUCT_MANAGE));
        assertFalse(AdminPermissionChecker.has("MONITOR_VIEWER", AdminPermission.RECONCILE_MANAGE));
        assertFalse(AdminPermissionChecker.has("MONITOR_VIEWER", AdminPermission.AFTER_SALE_REVIEW));
        assertFalse(AdminPermissionChecker.has("MONITOR_VIEWER", AdminPermission.ALERT_MANAGE));
        assertFalse(AdminPermissionChecker.has("MONITOR_VIEWER", AdminPermission.ACTIVITY_MANAGE));
        assertFalse(AdminPermissionChecker.has("MONITOR_VIEWER", AdminPermission.ADMIN_USER_MANAGE));
        assertFalse(AdminPermissionChecker.has("UNKNOWN_ROLE", AdminPermission.AUTHENTICATED));
    }

    @Test
    void monitorViewerIsForbiddenByMethodPermission() throws Exception {
        HandlerMethod handler = handlerFor(AdminProductController.class, "create", AdminProductDTO.class);
        AdminAuthenticationInterceptor interceptor = interceptorFor("MONITOR_VIEWER");
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer admin-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(request, response, handler));
        assertEquals(403, response.getStatus());
        assertTrue(response.getContentAsString().contains("无此操作权限"));
        assertEquals(null, UserContext.getUserId());
    }

    @Test
    void operatorCanCreateProductButCannotManageAdminUsers() throws Exception {
        AdminAuthenticationInterceptor interceptor = interceptorFor("OPERATOR");
        HandlerMethod productCreate = handlerFor(AdminProductController.class, "create", AdminProductDTO.class);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer admin-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(request, response, productCreate));
        assertEquals(7L, UserContext.getUserId());
        UserContext.clear();

        // 类级 @RequireAdminPermission(ADMIN_USER_MANAGE)：OPERATOR 无管理员账号管理权限
        Method list = AdminAccountController.class.getMethod("list", int.class, int.class, String.class, String.class, Integer.class);
        HandlerMethod adminList = new HandlerMethod(new AdminAccountController(), list);
        MockHttpServletRequest request2 = new MockHttpServletRequest();
        request2.addHeader("Authorization", "Bearer admin-token");
        MockHttpServletResponse response2 = new MockHttpServletResponse();
        AdminAuthenticationInterceptor interceptor2 = interceptorFor("OPERATOR");
        assertFalse(interceptor2.preHandle(request2, response2, adminList));
        assertEquals(403, response2.getStatus());
    }

    private HandlerMethod handlerFor(Class<?> controller, String methodName, Class<?>... args) throws Exception {
        Method method = controller.getMethod(methodName, args);
        Object bean;
        try {
            bean = controller.getDeclaredConstructor().newInstance();
        } catch (Exception e) {
            bean = mock(controller);
        }
        return new HandlerMethod(bean, method);
    }

    private AdminAuthenticationInterceptor interceptorFor(String role) {
        JwtTokenService jwt = mock(JwtTokenService.class);
        AdminAccountRepository repo = mock(AdminAccountRepository.class);
        Claims claims = mock(Claims.class);
        AdminUserEntity admin = new AdminUserEntity();
        admin.setId(7L);
        admin.setUsername("test-admin");
        admin.setStatus(1);
        admin.setRoleCode(role);
        when(jwt.parseClaims("admin-token")).thenReturn(claims);
        when(jwt.isAdminToken(claims)).thenReturn(true);
        when(claims.getId()).thenReturn("jti-" + role);
        when(claims.getSubject()).thenReturn("7");
        when(jwt.isBlacklist("jti-" + role)).thenReturn(false);
        when(repo.findById(7L)).thenReturn(admin);
        return new AdminAuthenticationInterceptor(jwt, repo, new ObjectMapper());
    }
}
