package com.chx.saleswithagent.VO;

import lombok.Data;

/*
*「我的」三个汇总数字
*首页右侧卡片用，不涉及明细
 */
@Data
public class MeSummaryVO {
    private long orderCount;
    private long addressCount;
    private long couponCount;
}
