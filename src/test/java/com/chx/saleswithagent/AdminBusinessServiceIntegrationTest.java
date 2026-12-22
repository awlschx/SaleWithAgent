package com.chx.saleswithagent;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Service.AdminBusinessService;
import com.chx.saleswithagent.VO.AdminBusinessOverviewVO;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.temporal.ChronoUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 经营看板聚合查询集成测试（只读真实 MySQL）。 */
@SpringBootTest
class AdminBusinessServiceIntegrationTest {

    @Resource
    private AdminBusinessService adminBusinessService;

    @Test
    void sevenDayOverviewReturnsCompleteShape() {
        AdminBusinessOverviewVO vo = adminBusinessService.overview(7);
        assertNotNull(vo.getGeneratedAt());
        assertEquals(7, vo.getDays());
        assertEquals(6, ChronoUnit.DAYS.between(vo.getFromDate(), vo.getToDate()));
        assertEquals(7, vo.getDaily().size());
        assertEquals(2, vo.getOrderTypes().size());
        assertEquals(6, vo.getAfterSaleDistribution().size());
        assertNotNull(vo.getGmv());
        assertNotNull(vo.getRefundAmount());
        assertNotNull(vo.getNetGmv());
        assertNotNull(vo.getAvgOrderValue());
        assertNotNull(vo.getPayRate());
        assertTrue(vo.getTotalOrders() >= 0);
        assertTrue(vo.getUserCount() >= 0);
        assertTrue(vo.getLowStockThreshold() > 0);
        assertEquals(vo.getFromDate(), vo.getDaily().get(0).getDate());
        assertEquals(vo.getToDate(), vo.getDaily().get(6).getDate());
    }

    @Test
    void invalidDaysRejected() {
        assertThrows(BizException.class, () -> adminBusinessService.overview(0));
        assertThrows(BizException.class, () -> adminBusinessService.overview(366));
    }
}
