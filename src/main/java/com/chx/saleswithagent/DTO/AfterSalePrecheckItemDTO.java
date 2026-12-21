package com.chx.saleswithagent.DTO;

import lombok.Data;

/**
 * 预检选中的售后商品行：优先 orderItemId；没有时可给 productId(+spec) 由 Java 在订单行内解析。
 * 注意：apply 提交时仍只接受 orderItemId，避免预检与提交口径不一致。
 */
@Data
public class AfterSalePrecheckItemDTO {
    private Long orderItemId;
    private Long productId;
    private String spec;
    private Integer quantity;
}
