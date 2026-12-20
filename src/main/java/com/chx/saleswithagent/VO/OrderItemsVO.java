package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;

@Data
public class OrderItemsVO {
    /** order_items.id：售后按订单行申请时定位用 */
    private Long orderItemId;
    private Long productId;
    private String productName;
    private String spec;
    private Integer quantity;
    private BigDecimal price;
    private Boolean reviewed;   //是否已评价，订单列表据此显示「评价 / 已评价」
}
