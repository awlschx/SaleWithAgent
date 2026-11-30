package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;
import java.util.Map;

/*
*评价统计
*平均分、总数、各星级条数，一次查出来给前端画汇总区
 */
@Data
public class ReviewSummaryVO {
    private BigDecimal average;                //平均分，保留一位小数
    private long total;                        //评价总数（只算status=1的）
    private Map<String, Long> distribution;    //{"5":21,"4":10,...}，key是星级字符串
}
