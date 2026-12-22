package com.chx.saleswithagent.DTO;

import lombok.Data;

import java.math.BigDecimal;

/** 商城后台优惠券模板新增/编辑请求 */
@Data
public class AdminCouponDTO {
    private String title;
    private BigDecimal minAmount;
    private BigDecimal offAmount;
    private String category;
    private Integer validDays;
    private Integer totalStock;
    /** 1=上架，0=下架；新增缺省为 1 */
    private Integer status;
}
