package com.chx.saleswithagent;

import com.chx.saleswithagent.Entity.AddressEntity;
import com.chx.saleswithagent.Entity.OrdersEntity;
import com.chx.saleswithagent.Repository.AddressRepository;
import com.chx.saleswithagent.Repository.OrdersRepository;
import com.chx.saleswithagent.Repository.SeckillRedisRepository;
import com.chx.saleswithagent.Service.Impl.SeckillAdmissionServiceImpl;
import com.chx.saleswithagent.VO.SeckillSubmitVO;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 重复提交命中 Redis S|orderNo 时，后端必须明确标记 existingOrder=true，
 * 不能把幂等命中已有订单当成一次新抢购成功。
 */
class SeckillAdmissionExistingOrderTest {

    @Test
    void existingSuccessReturnsExistingOrderFlagAndOriginalOrderStatus() {
        SeckillRedisRepository redis = mock(SeckillRedisRepository.class);
        AddressRepository addressRepository = mock(AddressRepository.class);
        OrdersRepository ordersRepository = mock(OrdersRepository.class);
        when(addressRepository.getAddressByIdAndUserId(10L, 20L)).thenReturn(mock(AddressEntity.class));
        when(redis.accept(eq(1L), eq(2L), eq(20L), anyString(), eq(10L), any()))
                .thenReturn("EXISTING_SUCCESS|SKOLD001");

        OrdersEntity order = new OrdersEntity();
        order.setOrderNo("SKOLD001");
        order.setSeckillQualificationId("old-qualification-id");
        order.setStatus(OrdersRepository.STATUS_PENDING_SHIP);
        order.setPayExpireAt(LocalDateTime.now().plusMinutes(10));
        when(ordersRepository.getOrderById("SKOLD001")).thenReturn(order);

        SeckillAdmissionServiceImpl service = new SeckillAdmissionServiceImpl("kafka");
        ReflectionTestUtils.setField(service, "seckillRedisRepository", redis);
        ReflectionTestUtils.setField(service, "addressRepository", addressRepository);
        ReflectionTestUtils.setField(service, "ordersRepository", ordersRepository);
        ReflectionTestUtils.setField(service, "meterRegistry", new SimpleMeterRegistry());

        SeckillSubmitVO vo = service.submit(1L, 2L, 20L, 10L);
        assertEquals(SeckillSubmitVO.STATE_SUCCESS, vo.getState());
        assertTrue(vo.isExistingOrder());
        assertEquals("SKOLD001", vo.getOrderNo());
        assertEquals("old-qualification-id", vo.getQualificationId());
        assertEquals(OrdersRepository.STATUS_PENDING_SHIP, vo.getOrderStatus());
        assertTrue(vo.getMessage().contains("请勿重复抢购"));
    }

    @Test
    void disabledAdmissionRejectsBeforeReservingStock() {
        var service = new SeckillAdmissionServiceImpl("in-process");
        var redis = mock(SeckillRedisRepository.class);
        ReflectionTestUtils.setField(service, "seckillRedisRepository", redis);
        ReflectionTestUtils.setField(service, "meterRegistry", new SimpleMeterRegistry());

        assertFalse(service.isAdmissionEnabled());
        var result = service.submit(1L, 2L, 20L, 10L);
        assertEquals(SeckillSubmitVO.STATE_FAILED, result.getState());
        assertEquals("ADMISSION_DISABLED", result.getReason());
        org.mockito.Mockito.verifyNoInteractions(redis);
    }

    @Test
    void freshAcceptedSubmissionIsNotMarkedExistingOrder() {
        SeckillRedisRepository redis = mock(SeckillRedisRepository.class);
        AddressRepository addressRepository = mock(AddressRepository.class);
        OrdersRepository ordersRepository = mock(OrdersRepository.class);
        when(addressRepository.getAddressByIdAndUserId(10L, 20L)).thenReturn(mock(AddressEntity.class));
        when(redis.accept(eq(1L), eq(2L), eq(20L), anyString(), eq(10L), any()))
                .thenReturn("ACCEPTED|new-qualification-id|1760000000000");

        SeckillAdmissionServiceImpl service = new SeckillAdmissionServiceImpl("kafka");
        ReflectionTestUtils.setField(service, "seckillRedisRepository", redis);
        ReflectionTestUtils.setField(service, "addressRepository", addressRepository);
        ReflectionTestUtils.setField(service, "ordersRepository", ordersRepository);
        ReflectionTestUtils.setField(service, "meterRegistry", new SimpleMeterRegistry());

        SeckillSubmitVO vo = service.submit(1L, 2L, 20L, 10L);
        assertEquals(SeckillSubmitVO.STATE_PROCESSING, vo.getState());
        assertFalse(vo.isExistingOrder());
        assertEquals("new-qualification-id", vo.getQualificationId());
    }
}
