package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;

/*
*预结算结果
*只给前端展示金额明细用，不落库、不核销优惠券
 */
@Data
public class OrderPreviewVO {
    private BigDecimal itemAmount;   //商品总额
    private BigDecimal shipFee;      //运费
    private BigDecimal discount;     //优惠金额
    private BigDecimal payAmount;    //应付金额
    private Long userCouponId;       //实际生效的优惠券，没生效为null
    private String couponMessage;    //优惠券没生效的原因
}
