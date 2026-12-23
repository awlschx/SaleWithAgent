package com.chx.saleswithagent.DTO;

import lombok.Data;

import java.math.BigDecimal;

/** 商城后台商品新增/编辑请求 */
@Data
public class AdminProductDTO {
    private String name;
    private String spec;
    private String category;
    private String description;
    private String detail;
    private BigDecimal price;
    private BigDecimal originalPrice;
    private Integer stock;
    private Integer hue;
    private String avatar;
}
