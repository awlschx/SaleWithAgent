package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/*
*内部订单详情：订单字段 + items + 脱敏地址快照 + userCouponId
*orderType 必须带出：仅待发货且 orderType=0 的普通单可取消
 */
@Data
public class OrderDetailVO {
    private String orderNo;
    private String status;
    /** 0=普通订单，1=秒杀订单 */
    private Integer orderType;
    private LocalDateTime createdAt;
    private LocalDateTime paidAt;
    private LocalDateTime payExpireAt;
    private LocalDateTime shipTime;
    private LocalDateTime receiveTime;
    private BigDecimal itemAmount;
    private BigDecimal shipFee;
    private BigDecimal discount;
    private BigDecimal payAmount;
    private String afterSaleStatus;
    private String afterSaleStatusText;
    private String afterSaleType;
    private String afterSaleTicketNo;
    private Boolean afterSaleActive;
    private List<OrderItemsVO> items;
    private MaskedAddressVO addressSnapshot;
    private Long userCouponId;
}
