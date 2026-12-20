package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;

@Data
public class CouponsTemplateVO {
    private Long id;
    private String title;
    private BigDecimal minAmount;
    private BigDecimal offAmount;
    private String category;   // null 或空 = 全场通用
    private Long validDays;    // 领取后有效天数
    private Long totalStock;   // 发行总量
    private Long claimedCount; // 已领取数量
    private Long remainingStock; // 剩余可领数量
}
