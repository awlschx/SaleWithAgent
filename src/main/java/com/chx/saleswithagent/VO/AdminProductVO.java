package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 商城后台商品视图 */
@Data
public class AdminProductVO {
    private Long id;
    private String name;
    private String spec;
    private String category;
    private String description;
    private String detail;
    private BigDecimal price;
    private BigDecimal originalPrice;
    private Integer stock;
    private Integer sales;
    private Integer hue;
    private String avatar;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
