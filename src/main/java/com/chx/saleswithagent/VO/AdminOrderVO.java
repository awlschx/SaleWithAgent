package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/** 商城后台订单视图（包含用户、支付、履约、售后占用摘要） */
@Data
public class AdminOrderVO {
    private Long id;
    private String orderNo;
    private Long userId;
    private String status;
    private Integer orderType;
    private String seckillQualificationId;
    private LocalDateTime payExpireAt;
    private LocalDateTime paidAt;
    private String paymentNo;
    private BigDecimal itemAmount;
    private BigDecimal shipFee;
    private BigDecimal discount;
    private BigDecimal payAmount;
    private AddressVO addressSnapshot;
    private Long userCouponId;
    private LocalDateTime createdAt;
    private LocalDateTime shipTime;
    private LocalDateTime receiveTime;
    private Boolean afterSaleActive;
    private String afterSaleStatus;
    private List<OrderItemsVO> items;
}
