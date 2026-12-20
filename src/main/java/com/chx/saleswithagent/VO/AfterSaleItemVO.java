package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;

@Data
public class AfterSaleItemVO {
    private Long orderItemId;
    private Long productId;
    private String productName;
    private String spec;
    private BigDecimal price;
    private Integer quantity;
    private BigDecimal refundAmount;
}
