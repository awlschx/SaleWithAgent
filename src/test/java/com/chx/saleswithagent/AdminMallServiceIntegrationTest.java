package com.chx.saleswithagent;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.DTO.AdminBannerDTO;
import com.chx.saleswithagent.DTO.AdminCouponDTO;
import com.chx.saleswithagent.DTO.AdminProductDTO;
import com.chx.saleswithagent.DTO.AdminUserCreateDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Service.AdminAccountService;
import com.chx.saleswithagent.Service.AdminBannerService;
import com.chx.saleswithagent.Service.AdminCouponService;
import com.chx.saleswithagent.Service.AdminOrderService;
import com.chx.saleswithagent.Service.AdminProductService;
import com.chx.saleswithagent.VO.AdminAccountVO;
import com.chx.saleswithagent.VO.AdminBannerVO;
import com.chx.saleswithagent.VO.AdminCouponVO;
import com.chx.saleswithagent.VO.AdminOrderVO;
import com.chx.saleswithagent.VO.AdminProductVO;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 商城后台服务集成测试：真实 MySQL，测试方法事务回滚，不留下测试数据。
 * 不访问 Redis/Kafka；发货等会改变真实订单状态的操作不在测试中执行。
 */
@SpringBootTest
@Transactional
class AdminMallServiceIntegrationTest {

    @Resource
    private AdminProductService adminProductService;
    @Resource
    private AdminCouponService adminCouponService;
    @Resource
    private AdminBannerService adminBannerService;
    @Resource
    private AdminOrderService adminOrderService;
    @Resource
    private AdminAccountService adminAccountService;

    @Test
    void productCrudAndDeleteReferenceGuard() {
        String name = "IT-ADMIN-PROD-" + System.nanoTime();
        AdminProductDTO dto = new AdminProductDTO();
        dto.setName(name);
        dto.setSpec("测试规格");
        dto.setCategory("测试分类");
        dto.setDescription("测试商品描述：核心卖点");
        dto.setDetail("测试商品详情：规格参数与使用说明");
        dto.setPrice(new BigDecimal("19.90"));
        dto.setOriginalPrice(new BigDecimal("29.90"));
        dto.setStock(10);
        dto.setHue(120);
        dto.setAvatar("https://example.com/it-product.png");

        AdminProductVO created = adminProductService.create(dto, 1L);
        assertNotNull(created.getId());
        assertEquals(name, created.getName());
        assertEquals("测试商品描述：核心卖点", created.getDescription());
        assertEquals("测试商品详情：规格参数与使用说明", created.getDetail());
        assertEquals(0, created.getSales());

        dto.setStock(7);
        dto.setPrice(new BigDecimal("18.80"));
        dto.setDescription("更新后的商品描述");
        AdminProductVO updated = adminProductService.update(created.getId(), dto, 1L);
        assertEquals(7, updated.getStock());
        assertEquals("更新后的商品描述", updated.getDescription());
        assertEquals(0, new BigDecimal("18.80").compareTo(updated.getPrice()));

        adminProductService.delete(created.getId(), 1L);
        assertThrows(BizException.class, () -> adminProductService.get(created.getId()));

        // 无效价格/库存必须被拒绝
        AdminProductDTO bad = new AdminProductDTO();
        bad.setName("bad");
        bad.setCategory("测试分类");
        bad.setPrice(BigDecimal.ZERO);
        bad.setStock(-1);
        assertThrows(BizException.class, () -> adminProductService.create(bad, 1L));
    }

    @Test
    void couponCrudAndDeleteGuard() {
        AdminCouponDTO dto = new AdminCouponDTO();
        dto.setTitle("IT-ADMIN-COUPON-" + System.nanoTime());
        dto.setMinAmount(new BigDecimal("100.00"));
        dto.setOffAmount(new BigDecimal("10.00"));
        dto.setCategory("测试分类");
        dto.setValidDays(7);
        dto.setTotalStock(50);
        dto.setStatus(1);

        AdminCouponVO created = adminCouponService.create(dto, 1L);
        assertNotNull(created.getId());
        assertEquals(0, created.getClaimedCount());

        dto.setStatus(0);
        dto.setTotalStock(60);
        AdminCouponVO updated = adminCouponService.update(created.getId(), dto, 1L);
        assertEquals(0, updated.getStatus());
        assertEquals(60, updated.getTotalStock());

        adminCouponService.delete(created.getId(), 1L);
        assertThrows(BizException.class, () -> adminCouponService.get(created.getId()));

        AdminCouponDTO bad = new AdminCouponDTO();
        bad.setTitle("bad");
        bad.setMinAmount(new BigDecimal("5.00"));
        bad.setOffAmount(new BigDecimal("10.00"));
        bad.setValidDays(7);
        bad.setTotalStock(1);
        assertThrows(BizException.class, () -> adminCouponService.create(bad, 1L));
    }

    @Test
    void bannerCrud() {
        AdminBannerDTO dto = new AdminBannerDTO();
        dto.setTitle("IT-ADMIN-BANNER-" + System.nanoTime());
        dto.setDescription("测试副标题");
        dto.setButtonText("去看看");
        dto.setBgColor("#112233");
        dto.setLinkType("CATEGORY");
        dto.setLinkTarget("测试分类");
        dto.setSort(5);
        dto.setEnabled(0);
        dto.setImage("https://example.com/it-banner.png");

        AdminBannerVO created = adminBannerService.create(dto, 1L);
        assertNotNull(created.getId());
        assertEquals(0, created.getEnabled());

        dto.setEnabled(1);
        dto.setSort(1);
        AdminBannerVO updated = adminBannerService.update(created.getId(), dto, 1L);
        assertEquals(1, updated.getEnabled());
        assertEquals(1, updated.getSort());

        adminBannerService.delete(created.getId(), 1L);
        assertThrows(BizException.class, () -> adminBannerService.get(created.getId()));

        AdminBannerDTO bad = new AdminBannerDTO();
        bad.setTitle("bad");
        bad.setLinkType("UNKNOWN");
        bad.setLinkTarget("x");
        assertThrows(BizException.class, () -> adminBannerService.create(bad, 1L));
    }

    @Test
    void adminOrderListAndDetailAreReadable() {
        PageResult<AdminOrderVO> page = adminOrderService.list(1, 5, null, null, null, null);
        assertNotNull(page);
        assertTrue(page.getTotal() >= 0);
        if (!page.getItems().isEmpty()) {
            AdminOrderVO summary = page.getItems().get(0);
            AdminOrderVO detail = adminOrderService.get(summary.getOrderNo());
            assertEquals(summary.getOrderNo(), detail.getOrderNo());
            assertNotNull(detail.getItems());
        }
    }

    @Test
    void adminAccountLifecycleCreateDisableReset() {
        String username = "it_admin_" + System.nanoTime();
        AdminUserCreateDTO dto = new AdminUserCreateDTO();
        dto.setUsername(username);
        dto.setPassword("TestPass123");
        dto.setNickname("集成测试管理员");
        dto.setRole("OPERATOR");

        AdminAccountVO created = adminAccountService.create(dto, 1L);
        assertNotNull(created.getId());
        assertEquals("OPERATOR", created.getRole());
        assertEquals("运营", created.getRoleName());
        assertEquals(1, created.getStatus());

        AdminAccountVO disabled = adminAccountService.updateStatus(created.getId(), 0, 1L);
        assertEquals(0, disabled.getStatus());
        AdminAccountVO reset = adminAccountService.resetPassword(created.getId(), "NewPass456", 1L);
        assertEquals(username, reset.getUsername());

        // 角色/状态参数非法必须拒绝
        assertThrows(BizException.class, () -> adminAccountService.updateStatus(created.getId(), 2, 1L));
        AdminUserCreateDTO bad = new AdminUserCreateDTO();
        bad.setUsername("bad_" + System.nanoTime());
        bad.setPassword("short");
        bad.setRole("OPERATOR");
        assertThrows(BizException.class, () -> adminAccountService.create(bad, 1L));
    }
}
