package com.chx.saleswithagent.DTO;

import lombok.Data;

import java.util.List;

/**
 * 售后只读预检请求（Python Agent 使用）：不锁单、不写库，只做资格/商品行/数量/金额试算。
 */
@Data
public class AfterSalePrecheckDTO {
    private String orderNo;
    /** REFUND_ONLY / RETURN_REFUND / EXCHANGE（EXCHANGE 由 AS-002 元数据规则判定不支持） */
    private String afterSaleType;
    /** 可选：指定商品行/数量；缺省时按订单状态推导（整单类订单自动整单，已完成普通单返回可退明细/最大可退金额） */
    private List<AfterSalePrecheckItemDTO> items;
}
