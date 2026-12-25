package com.chx.saleswithagent;

import com.chx.saleswithagent.Mq.SeckillCircuitMonitor;
import com.chx.saleswithagent.Mq.SeckillKafkaLagInspector;
import com.chx.saleswithagent.Repository.SeckillOrderRepository;
import com.chx.saleswithagent.Service.Impl.SeckillAdmissionServiceImpl;
import com.chx.saleswithagent.Service.SeckillCircuitBreaker;
import com.chx.saleswithagent.VO.SeckillSubmitVO;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** P1 秒杀动态熔断：Kafka/Stream 健康探测 -> 熔断打开/恢复、入口关闭。 */
class SeckillCircuitBreakerTest {

    @Test
    void breakerOpensAfterFailureThresholdAndRecoversAfterCooldown() {
        SeckillCircuitBreaker breaker = new SeckillCircuitBreaker();
        breaker.configureForTest(true, 2, 2, 0, 1000, 500);

        breaker.report(false, -1, -1, "kafka_unavailable");
        assertFalse(breaker.isOpen(), "单次失败不应立即抖动打开");
        breaker.report(false, -1, -1, "kafka_unavailable");
        assertTrue(breaker.isOpen());
        assertFalse(breaker.allowsAdmission());

        breaker.report(true, 10, 10, null);
        assertTrue(breaker.isOpen(), "恢复需要连续成功次数");
        breaker.report(true, 10, 10, null);
        assertFalse(breaker.isOpen());
        assertTrue(breaker.allowsAdmission());
    }

    @Test
    void monitorProbesKafkaAndRedisStreamPendingToOpenCircuit() throws Exception {
        SeckillCircuitBreaker breaker = new SeckillCircuitBreaker();
        breaker.configureForTest(true, 2, 2, 0, 1000, 500);
        SeckillKafkaLagInspector inspector = mock(SeckillKafkaLagInspector.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("rawtypes")
        StreamOperations ops = mock(StreamOperations.class);
        @SuppressWarnings("unchecked")
        PendingMessages pending = mock(PendingMessages.class);
        SeckillOrderRepository orderRepository = mock(SeckillOrderRepository.class);

        SeckillCircuitMonitor monitor = new SeckillCircuitMonitor();
        ReflectionTestUtils.setField(monitor, "circuitBreaker", breaker);
        ReflectionTestUtils.setField(monitor, "lagInspector", inspector);
        ReflectionTestUtils.setField(monitor, "stringRedisTemplate", redis);
        ReflectionTestUtils.setField(monitor, "seckillOrderRepository", orderRepository);
        ReflectionTestUtils.setField(monitor, "relayGroup", "relay");

        // Kafka broker/consumer group 探测失败：两次失败后打开
        when(inspector.consumerLagForCircuit()).thenThrow(new IllegalStateException("broker down"));
        when(orderRepository.listActivityProductRefs()).thenReturn(List.of());
        monitor.probe();
        assertFalse(breaker.isOpen());
        monitor.probe();
        assertTrue(breaker.isOpen());
        assertTrue(breaker.snapshot().reason().contains("kafka_unavailable"));

        // Kafka 恢复正常但 Redis Stream 待处理 600 超过阈值：仍应判不健康
        breaker.configureForTest(true, 1, 2, 0, 1000, 500);
        breaker.report(true, 0, 0, null);
        org.mockito.Mockito.doReturn(10L).when(inspector).consumerLagForCircuit();
        when(orderRepository.listActivityProductRefs())
                .thenReturn(List.of(new SeckillOrderRepository.ActivityProductRef(1L, 2L)));
        when(redis.opsForStream()).thenReturn(ops);
        when(pending.size()).thenReturn(600);
        when(ops.pending(anyString(), anyString(), any(Range.class), anyLong())).thenReturn(pending);
        monitor.probe();
        assertEquals(600L, breaker.snapshot().streamPending());
        assertTrue(breaker.isOpen());
        assertTrue(breaker.snapshot().reason().contains("stream_pending"));
    }

    @Test
    void openCircuitClosesAdmissionEntry() {
        SeckillCircuitBreaker breaker = new SeckillCircuitBreaker();
        breaker.configureForTest(true, 1, 2, 0, 1000, 500);
        breaker.report(false, -1, -1, "kafka_unavailable");
        assertTrue(breaker.isOpen());

        SeckillAdmissionServiceImpl service = new SeckillAdmissionServiceImpl("kafka");
        ReflectionTestUtils.setField(service, "seckillCircuitBreaker", breaker);
        ReflectionTestUtils.setField(service, "meterRegistry",
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        assertFalse(service.isAdmissionEnabled());
        SeckillSubmitVO result = service.submit(1L, 2L, 3L, 4L);
        assertEquals(SeckillSubmitVO.STATE_FAILED, result.getState());
        assertEquals("SYSTEM_BUSY", result.getReason());
    }
}
