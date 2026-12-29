package com.chx.saleswithagent;

import com.chx.saleswithagent.Constant.AdminRole;
import com.chx.saleswithagent.Controller.AdminOrderController;
import com.chx.saleswithagent.Controller.OrdersController;
import com.chx.saleswithagent.Entity.AdminUserEntity;
import com.chx.saleswithagent.Interceptor.PythonAgentInterceptor;
import com.chx.saleswithagent.Repository.AdminAccountRepository;
import com.chx.saleswithagent.Repository.AdminOrderRepository;
import com.chx.saleswithagent.Repository.OrdersRepository;
import com.chx.saleswithagent.Security.JwtTokenService;
import com.chx.saleswithagent.Service.CouponsService;
import com.chx.saleswithagent.Service.Impl.AdminOrderServiceImpl;
import com.chx.saleswithagent.Service.OrdersService;
import com.chx.saleswithagent.Service.SeckillPaymentService;
import com.chx.saleswithagent.VO.AdminOrderVO;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({OrdersController.class, AdminOrderController.class})
@Import(AdminOrderServiceImpl.class)
class OrderShippingAuthorizationTest {
    private static final String ORDER_NO = "ORDER-TEST";
    private static final String ADMIN_SHIPPING_PATH = "/api/admin/orders/{orderNo}/ship";
    private static final long ADMIN_ID = 7L;

    @Autowired
    private MockMvc mvc;
    @MockitoBean
    private JwtTokenService jwtTokenService;
    @MockitoBean
    private AdminAccountRepository adminAccountRepository;
    @MockitoBean
    private AdminOrderRepository adminOrderRepository;
    @MockitoBean
    private OrdersService ordersService;
    @MockitoBean
    private CouponsService couponsService;
    @MockitoBean
    private SeckillPaymentService seckillPaymentService;
    @MockitoBean
    private PythonAgentInterceptor pythonAgentInterceptor;

    @Test
    void customerCannotShipThroughEitherRoute() throws Exception {
        recognizeToken("test-customer", 11L, false);

        mvc.perform(post("/api/orders/{orderNo}/ship", ORDER_NO)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer test-customer"))
                .andExpect(status().isNotFound());
        mvc.perform(post(ADMIN_SHIPPING_PATH, ORDER_NO)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer test-customer"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(ordersService, adminOrderRepository);
    }

    @Test
    void readOnlyAdministratorCannotShip() throws Exception {
        recognizeAdministrator(AdminRole.AFTER_SALE_REVIEWER);

        mvc.perform(post(ADMIN_SHIPPING_PATH, ORDER_NO)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer test-admin"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(ordersService, adminOrderRepository);
    }

    @Test
    void orderManagerShipsThroughTheExistingOrderService() throws Exception {
        recognizeAdministrator(AdminRole.OPERATOR);
        AdminOrderVO pending = new AdminOrderVO();
        pending.setOrderNo(ORDER_NO);
        pending.setStatus(OrdersRepository.STATUS_PENDING_SHIP);
        AdminOrderVO shipped = new AdminOrderVO();
        shipped.setOrderNo(ORDER_NO);
        shipped.setStatus(OrdersRepository.STATUS_SHIPPED);
        when(adminOrderRepository.findByOrderNo(ORDER_NO)).thenReturn(pending, shipped);

        mvc.perform(post(ADMIN_SHIPPING_PATH, ORDER_NO)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer test-admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.orderNo").value(ORDER_NO))
                .andExpect(jsonPath("$.data.status").value(OrdersRepository.STATUS_SHIPPED));

        verify(ordersService).shipOrders(ORDER_NO);
    }

    private void recognizeAdministrator(AdminRole role) {
        recognizeToken("test-admin", ADMIN_ID, true);
        AdminUserEntity admin = new AdminUserEntity();
        admin.setId(ADMIN_ID);
        admin.setStatus(1);
        admin.setRoleCode(role.name());
        when(adminAccountRepository.findById(ADMIN_ID)).thenReturn(admin);
    }

    private void recognizeToken(String token, long subjectId, boolean admin) {
        Claims claims = Jwts.claims().subject(Long.toString(subjectId)).id(token).build();
        when(jwtTokenService.parseClaims(token)).thenReturn(claims);
        when(jwtTokenService.isAdminToken(claims)).thenReturn(admin);
    }
}
