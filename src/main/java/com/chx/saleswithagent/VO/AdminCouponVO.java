package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 商城后台优惠券模板视图 */
@Data
public class AdminCouponVO {
    private Long id;
    private String title;
    private BigDecimal minAmount;
    private BigDecimal offAmount;
    private String category;
    private Integer validDays;
    private Integer totalStock;
    private Integer claimedCount;
    private Integer status;
    private LocalDateTime createdAt;
}
