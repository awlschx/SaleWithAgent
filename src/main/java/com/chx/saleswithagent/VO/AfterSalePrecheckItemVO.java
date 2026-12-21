package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 预检订单商品行快照：购买数量/已占用数量/可申请数量/本次预检申请数量/预检可退金额。
 */
@Data
public class AfterSalePrecheckItemVO {
    private Long orderItemId;
    private Long productId;
    private String productName;
    private String spec;
    private BigDecimal price;
    private Integer purchasedQuantity;
    /** 已占用数量：进行中/已完成售后单占用（与 apply 的 getUsedQuantitiesByOrderItem 同口径） */
    private Integer usedQuantity;
    /** 可申请数量 = max(0, purchased - used) */
    private Integer availableQuantity;
    /** 本次预检选中的数量；未选中该行时为 null */
    private Integer requestedQuantity;
    /** 本次预检该行可退金额（预检校验通过时才有值） */
    private BigDecimal refundAmount;
}
