package com.chx.saleswithagent.Entity;

import lombok.Data;

import java.math.BigDecimal;

@Data
public class OrdersItemsEntity {
    private Long orderId;
    /** order_items.id：售后按订单行申请时定位用 */
    private Long orderItemId;
    private String productName;
    private Long productId;
    private String spec;
    private Integer quantity;
    private BigDecimal price;
    private Boolean reviewed;   //当前用户是否已评价过这个订单项
}
