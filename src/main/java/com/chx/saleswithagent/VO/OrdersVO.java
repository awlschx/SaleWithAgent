package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

@Data
public class OrdersVO {
    private Long id;
    private String orderNo;
    private String status;
    /** 0=普通订单，1=秒杀订单 */
    private Integer orderType;
    /** 待支付截止时间，非待支付单为 null */
    private LocalDateTime payExpireAt;
    /** 支付成功时间 */
    private LocalDateTime paidAt;
    private BigDecimal itemAmount;
    private BigDecimal shipFee;
    private BigDecimal discount;
    private BigDecimal payAmount;
    private AddressVO addressSnapshot;
    private Long userCouponId;
    private LocalDateTime createdAt;
    private LocalDateTime shipTime;
    private LocalDateTime receiveTime;
    private List<OrderItemsVO> items;
}
