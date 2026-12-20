package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/*
*内部订单列表项：只给 Python 客服工具使用
*不包含 addressSnapshot（含姓名和完整手机号），也不暴露数据库 id / userCouponId
 */
@Data
public class OrderListItemVO {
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
    private List<OrderItemsVO> items;
}
