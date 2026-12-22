package com.chx.saleswithagent;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Repository.SeckillAdminRepository;
import com.chx.saleswithagent.Repository.SeckillReconcileRepository;
import com.chx.saleswithagent.Service.Impl.SeckillAdminServiceImpl;
import com.chx.saleswithagent.Service.SeckillReleaseService;
import com.chx.saleswithagent.VO.SeckillActivityAdminVO;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 秒杀管理高风险策略单元测试：
 * 1) OPEN 对账差异时强制禁止解冻；
 * 2) 手动提前结束跳过 end_at 但复用统一结束释放服务并写审计。
 */
class SeckillAdminPolicyTest {

    @Test
    void unfreezeIsBlockedWhenOpenReconcileDiffExists() {
        SeckillAdminRepository adminRepository = mock(SeckillAdminRepository.class);
        SeckillReconcileRepository reconcileRepository = mock(SeckillReconcileRepository.class);
        SeckillReleaseService releaseService = mock(SeckillReleaseService.class);
        when(reconcileRepository.countOpenDiffs(1L)).thenReturn(2L);

        SeckillAdminServiceImpl service = service(adminRepository, reconcileRepository, releaseService);
        BizException ex = assertThrows(BizException.class,
                () -> service.unfreezeActivity(1L, "req-unfreeze-1", 9L));
        assertTrue(ex.getMessage().contains("存在未处理的对账差异，禁止解冻活动"));
        verifyNoInteractions(adminRepository);
        verifyNoInteractions(releaseService);
    }

    @Test
    void manualEndCallsUnifiedReleaseAndWritesAudit() {
        SeckillAdminRepository adminRepository = mock(SeckillAdminRepository.class);
        SeckillReconcileRepository reconcileRepository = mock(SeckillReconcileRepository.class);
        SeckillReleaseService releaseService = mock(SeckillReleaseService.class);
        LocalDateTime now = LocalDateTime.now();
        SeckillAdminRepository.ActivityAdminRow running =
                new SeckillAdminRepository.ActivityAdminRow(1L, "测试活动", 1, 0,
                        now.minusHours(1), now.plusHours(1));
        SeckillAdminRepository.ActivityAdminRow ended =
                new SeckillAdminRepository.ActivityAdminRow(1L, "测试活动", 2, 0,
                        now.minusHours(1), now.plusHours(1));
        when(adminRepository.findAuditByRequestId("end-req-1")).thenReturn(null);
        when(adminRepository.lockActivity(1L)).thenReturn(running);
        when(adminRepository.findActivity(1L)).thenReturn(ended);
        when(adminRepository.findActivityProducts(1L)).thenReturn(List.of());
        when(reconcileRepository.countOpenDiffs(1L)).thenReturn(0L);

        SeckillAdminServiceImpl service = service(adminRepository, reconcileRepository, releaseService);
        SeckillActivityAdminVO vo = service.endActivity(1L, "end-req-1", 9L);

        verify(releaseService).endActivityManually(1L);
        verify(adminRepository).insertAudit(eq(1L), eq("END"), eq(9L), eq("end-req-1"), anyString());
        assertEquals(2, vo.getStatus());
        assertEquals("测试活动", vo.getName());
    }

    @Test
    void manualEndReplayIsIdempotent() {
        SeckillAdminRepository adminRepository = mock(SeckillAdminRepository.class);
        SeckillReconcileRepository reconcileRepository = mock(SeckillReconcileRepository.class);
        SeckillReleaseService releaseService = mock(SeckillReleaseService.class);
        LocalDateTime now = LocalDateTime.now();
        SeckillAdminRepository.AuditRow audit =
                new SeckillAdminRepository.AuditRow(100L, 1L, "END", 9L, "end-req-2");
        when(adminRepository.findAuditByRequestId("end-req-2")).thenReturn(audit);
        when(adminRepository.findActivity(1L))
                .thenReturn(new SeckillAdminRepository.ActivityAdminRow(1L, "测试活动", 2, 0,
                        now.minusHours(1), now.plusHours(1)));
        when(adminRepository.findActivityProducts(1L)).thenReturn(List.of());
        when(reconcileRepository.countOpenDiffs(1L)).thenReturn(0L);

        SeckillAdminServiceImpl service = service(adminRepository, reconcileRepository, releaseService);
        service.endActivity(1L, "end-req-2", 9L);

        verify(releaseService, never()).endActivityManually(1L);
        verify(adminRepository, never()).insertAudit(eq(1L), eq("END"), eq(9L), eq("end-req-2"), anyString());
    }

    private SeckillAdminServiceImpl service(SeckillAdminRepository adminRepository,
                                            SeckillReconcileRepository reconcileRepository,
                                            SeckillReleaseService releaseService) {
        SeckillAdminServiceImpl service = new SeckillAdminServiceImpl();
        ReflectionTestUtils.setField(service, "adminRepository", adminRepository);
        ReflectionTestUtils.setField(service, "reconcileRepository", reconcileRepository);
        ReflectionTestUtils.setField(service, "seckillReleaseService", releaseService);
        ReflectionTestUtils.setField(service, "objectMapper", new tools.jackson.databind.ObjectMapper());
        return service;
    }
}
