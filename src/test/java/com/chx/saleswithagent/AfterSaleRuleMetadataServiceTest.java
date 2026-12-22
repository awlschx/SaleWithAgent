package com.chx.saleswithagent;

import com.chx.saleswithagent.Service.AfterSaleRuleMetadataService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Java 售后规则元数据引擎单元测试：与 Python 政策同规则 id 的订单级决策矩阵。
 * 商品行/数量/金额由 AfterSaleServiceIntegrationTest 覆盖。
 */
class AfterSaleRuleMetadataServiceTest {

    private final AfterSaleRuleMetadataService service =
            new AfterSaleRuleMetadataService(new ObjectMapper(), "2026-12-21.2");

    @Test
    void metadataVersionAndRulesMatchAgreedPolicy() {
        assertEquals("2026-12-21.2", service.policyVersion());
        assertEquals("after-sale", service.metadata().path("policy_id").asText());
        assertEquals(12, service.metadata().path("rules").size());
        assertEquals(168, service.receiveWindowHours());
        // 启动时版本不一致必须 fail fast，避免 Java 配置与元数据漂移
        assertThrows(IllegalStateException.class,
                () -> new AfterSaleRuleMetadataService(new ObjectMapper(), "1999-01-01"));
    }

    @Test
    void orderLevelDecisionMatrix() {
        // 待发货仅退款 → AS-201 eligible
        AfterSaleRuleMetadataService.Decision pendingShip = service.evaluate(facts(
                "待发货", 0, "REFUND_ONLY", false, null, false));
        assertEquals("eligible", pendingShip.decision());
        assertEquals("AS-201", pendingShip.matchedRuleId());
        assertEquals("PENDING_SHIP_REFUND_ELIGIBLE", pendingShip.reasonCode());

        // 待发货退货退款 → AS-101 ineligible
        AfterSaleRuleMetadataService.Decision pendingShipReturn = service.evaluate(facts(
                "待发货", 0, "RETURN_REFUND", false, null, false));
        assertEquals("ineligible", pendingShipReturn.decision());
        assertEquals("AS-101", pendingShipReturn.matchedRuleId());
        assertEquals("不好意思，不允许退货", pendingShipReturn.message());

        // 秒杀待收货仅退款（已支付）→ AS-202 eligible
        AfterSaleRuleMetadataService.Decision seckillReceive = service.evaluate(facts(
                "待收货", 1, "REFUND_ONLY", true, null, false));
        assertEquals("eligible", seckillReceive.decision());
        assertEquals("AS-202", seckillReceive.matchedRuleId());

        // 秒杀已完成退货退款 → SK-002
        AfterSaleRuleMetadataService.Decision seckillReturn = service.evaluate(facts(
                "已完成", 1, "RETURN_REFUND", true, 1.0, false));
        assertEquals("ineligible", seckillReturn.decision());
        assertEquals("SK-002", seckillReturn.matchedRuleId());
        assertEquals("秒杀订单仅支持仅退款", seckillReturn.message());

        // 秒杀未支付 → SK-001 优先于 AS-201
        AfterSaleRuleMetadataService.Decision unpaidSeckill = service.evaluate(facts(
                "待发货", 1, "REFUND_ONLY", false, null, false));
        assertEquals("ineligible", unpaidSeckill.decision());
        assertEquals("SK-001", unpaidSeckill.matchedRuleId());

        // 进行中售后 → AS-003（错误码 AFTER_SALE_DUPLICATED）
        AfterSaleRuleMetadataService.Decision active = service.evaluate(facts(
                "待发货", 0, "REFUND_ONLY", false, null, true));
        assertEquals("ineligible", active.decision());
        assertEquals("AS-003", active.matchedRuleId());
        assertEquals("AFTER_SALE_DUPLICATED", active.errorCode());

        // 已完成普通订单 168h 边界：退货退款 eligible（AS-203）
        AfterSaleRuleMetadataService.Decision boundary = service.evaluate(facts(
                "已完成", 0, "RETURN_REFUND", true, 168.0, false));
        assertEquals("eligible", boundary.decision());
        assertEquals("AS-203", boundary.matchedRuleId());

        // 已完成普通订单超时 0.1h → AS-301
        AfterSaleRuleMetadataService.Decision over = service.evaluate(facts(
                "已完成", 0, "RETURN_REFUND", true, 168.1, false));
        assertEquals("ineligible", over.decision());
        assertEquals("AS-301", over.matchedRuleId());

        // 已完成但缺签收时间 → AS-302（不误判为 need_info）
        AfterSaleRuleMetadataService.Decision missingReceive = service.evaluate(facts(
                "已完成", 0, "RETURN_REFUND", true, null, false));
        assertEquals("ineligible", missingReceive.decision());
        assertEquals("AS-302", missingReceive.matchedRuleId());

        // 换货 → AS-002（优先于可申请规则）
        AfterSaleRuleMetadataService.Decision exchange = service.evaluate(facts(
                "已完成", 0, "EXCHANGE", true, 1.0, false));
        assertEquals("ineligible", exchange.decision());
        assertEquals("AS-002", exchange.matchedRuleId());
        assertEquals("TYPE_EXCHANGE_UNSUPPORTED", exchange.reasonCode());

        // 不支持的状态 → 默认 RULE_NOT_MATCHED
        AfterSaleRuleMetadataService.Decision cancelled = service.evaluate(facts(
                "已取消", 0, "REFUND_ONLY", false, null, false));
        assertEquals("ineligible", cancelled.decision());
        assertEquals("RULE_NOT_MATCHED", cancelled.reasonCode());
        assertFalse(cancelled.matchedRuleId() != null);
    }

    private Map<String, Object> facts(String status, int orderType, String afterSaleType,
                                      boolean paid, Double hoursSinceReceive, boolean active) {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("order.status", status);
        facts.put("order.order_type", orderType);
        facts.put("order.receive_time", hoursSinceReceive == null ? null : "2026-12-22T00:00:00");
        facts.put("order.paid_at", paid ? "2026-12-22T00:00:00" : null);
        facts.put("order.after_sale_active", active);
        facts.put("hours_since_receive", hoursSinceReceive);
        facts.put("request.after_sale_type", afterSaleType);
        return facts;
    }
}
