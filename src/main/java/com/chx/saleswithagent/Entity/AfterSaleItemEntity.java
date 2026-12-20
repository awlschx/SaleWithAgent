package com.chx.saleswithagent.Entity;

import lombok.Data;

import java.math.BigDecimal;

@Data
public class AfterSaleItemEntity {
    private Long id;
    private Long ticketId;
    private Long orderItemId;
    private Long productId;
    private String productName;
    private String spec;
    private BigDecimal price;
    private Integer quantity;
    private BigDecimal refundAmount;
}
